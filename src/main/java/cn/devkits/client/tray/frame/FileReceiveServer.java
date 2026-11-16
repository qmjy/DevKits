package cn.devkits.client.tray.frame;

import cn.devkits.client.util.DKSysUtil;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.swing.filechooser.FileSystemView;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 局域网文件接收服务。
 *
 * <p>断点续传完全由客户端驱动：客户端上传前先调用 /status 查询断点，再按 Content-Range
 * 分片续传；服务端只负责把数据追加到半成品文件，写满后落盘为最终文件。
 * 服务端不保存任何「暂停 / 恢复」状态，也不向客户端下发暂停指令。</p>
 */
public class FileReceiveServer {

    private static final Logger LOGGER = LoggerFactory.getLogger(FileReceiveServer.class);
    private static final int DEFAULT_PORT = 9876;
    private static final int MAX_PORT_ATTEMPTS = 50;
    private static final int BUFFER_SIZE = 64 * 1024;
    private static final String UPLOAD_PAGE_PATH = "web/file_receive.html";

    /** 未完成文件的暂存目录（相对保存目录），跨应用重启仍可续传 */
    private static final String PART_DIR_NAME = ".devkits-parts";
    private static final String PART_SUFFIX = ".part";

    private static final int RANGE_START = 0;
    private static final int RANGE_END = 1;
    private static final int RANGE_TOTAL = 2;
    /** 完成结果短期缓存：避免最后一片的完成响应丢失后，客户端重传生成重复文件 */
    private static final long COMPLETE_CACHE_MS = 60_000L;

    private HttpServer httpServer;
    private ExecutorService executor;
    private File saveDir;
    private Path partsDir;
    private String uploadPage;
    private final AtomicInteger taskSeq = new AtomicInteger();
    /** id -> 任务（仅用于界面展示，全部保留，进度不清零） */
    private final Map<Integer, TransferTask> tasks = new ConcurrentHashMap<>();
    /** 文件身份 -> 当前未完成任务（用于同名同内容续传时复用同一行） */
    private final Map<String, TransferTask> tasksByKey = new ConcurrentHashMap<>();
    /** 每个文件身份一把锁，避免同一文件的多个请求并发写坏半成品 */
    private final Map<String, Object> keyLocks = new ConcurrentHashMap<>();
    /** 文件身份 -> 完成时间（幂等缓存，非暂停/恢复状态） */
    private final Map<String, Long> completedAt = new ConcurrentHashMap<>();
    /**
     * 正在写入半成品的文件身份。/status 见到它就绕开写锁直接读文件长度，
     * 这样客户端在上传途中也能查到实时进度，不会被本次上传阻塞。
     */
    private final Set<String> receiving = ConcurrentHashMap.newKeySet();

    public synchronized void start() throws IOException {
        if (httpServer != null) return;
        if (saveDir == null) saveDir = resolveSaveDir();
        if (!saveDir.exists() && !saveDir.mkdirs()) {
            throw new IOException("Can not create save directory: " + saveDir.getAbsolutePath());
        }
        partsDir = saveDir.toPath().resolve(PART_DIR_NAME);
        Files.createDirectories(partsDir);

        IOException lastException = null;
        for (int i = 0; i < MAX_PORT_ATTEMPTS; i++) {
            try {
                httpServer = HttpServer.create(new InetSocketAddress(DEFAULT_PORT + i), 0);
                break;
            } catch (IOException e) {
                lastException = e;
                LOGGER.warn("Port {} is occupied, try next one", DEFAULT_PORT + i);
            }
        }
        if (httpServer == null) {
            throw lastException != null ? lastException : new IOException("No available port for file receive server");
        }
        executor = Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable, "file-receive-worker");
            thread.setDaemon(true);
            return thread;
        });
        httpServer.setExecutor(executor);
        httpServer.createContext("/", new RootPageHandler());
        httpServer.createContext("/status", new StatusHandler());
        httpServer.createContext("/upload", new UploadHandler());
        uploadPage = loadUploadPage();
        httpServer.start();
        LOGGER.info("File receive server started on port {}", getPort());
    }

    public synchronized void stop() {
        if (httpServer != null) { httpServer.stop(1); httpServer = null; }
        if (executor != null) { executor.shutdownNow(); executor = null; }
        tasks.clear();
        tasksByKey.clear();
        keyLocks.clear();
        completedAt.clear();
        receiving.clear();
    }

    public boolean isRunning() { return httpServer != null; }
    public int getPort() { return httpServer != null ? httpServer.getAddress().getPort() : DEFAULT_PORT; }
    public File getSaveDir() { return saveDir; }

    public List<TransferTask> getTasks() {
        List<TransferTask> snapshot = new ArrayList<>(tasks.values());
        snapshot.sort(Comparator.comparingInt(t -> t.id));
        return snapshot;
    }

    /** 取消任务并删除半成品，重新选择同一文件时会从头开始 */
    public void cancelTask(int id) {
        TransferTask task = tasks.get(id);
        if (task == null) return;
        task.cancel();
        tasksByKey.remove(task.key, task);
        completedAt.remove(task.key);
        try {
            Files.deleteIfExists(partPath(task.key));
        } catch (IOException e) {
            LOGGER.warn("Delete partial file failed: {}", e.getMessage());
        }
    }

    private String loadUploadPage() throws IOException {
        try (InputStream in = FileReceiveServer.class.getClassLoader().getResourceAsStream(UPLOAD_PAGE_PATH)) {
            if (in == null) throw new IOException("Upload page not found: " + UPLOAD_PAGE_PATH);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    public static File resolveSaveDir() {
        if (DKSysUtil.isWindows()) return FileSystemView.getFileSystemView().getDefaultDirectory();
        return new File(System.getProperty("user.home"), "Documents");
    }

    private class RootPageHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            try {
                String path = exchange.getRequestURI().getPath();
                if ("/".equals(path) || "/index.html".equals(path)) {
                    byte[] body = uploadPage.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
                    exchange.getResponseHeaders().set("Cache-Control", "no-store");
                    exchange.sendResponseHeaders(200, body.length);
                    try (OutputStream os = exchange.getResponseBody()) { os.write(body); }
                } else {
                    exchange.sendResponseHeaders(404, -1);
                }
            } finally { exchange.close(); }
        }
    }

    /**
     * 断点查询：GET /status?name=xx&size=xx&lm=xx&fp=xx
     * 返回 {"offset":已接收字节数,"total":文件总大小,"done":是否已完整接收}
     */
    private class StatusHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            try {
                if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                    exchange.sendResponseHeaders(405, -1);
                    return;
                }
                Map<String, String> query = parseQuery(exchange.getRequestURI().getRawQuery());
                String name = sanitizeFileName(query.getOrDefault("name", "unnamed"));
                long total = parseLong(query.get("size"), 0L);
                String key = identityKey(name, total, query.get("lm"), query.get("fp"));

                if (receiving.contains(key)) {
                    // 这个文件正在写分片：直接读半成品当前长度，绝不排在写锁后面，
                    // 否则客户端上传途中的进度查询会一直挂到本片结束
                    Path part = partPath(key);
                    long size = Files.isRegularFile(part) ? Files.size(part) : 0L;
                    respondJson(exchange, 200, jsonOffset(size, total, false));
                    return;
                }

                Object lock = keyLocks.computeIfAbsent(key, k -> new Object());
                synchronized (lock) {
                    migrateLegacyPart(key, name, total, query.get("olm"), query.get("fp"));
                    Path part = partPath(key);
                    long existing = Files.isRegularFile(part) ? Files.size(part) : 0L;
                    if (total > 0 && existing > total) {
                        // 半成品比目标文件还大，数据不可信，丢弃重传
                        Files.deleteIfExists(part);
                        existing = 0L;
                    }
                    if (total > 0 && existing >= total) {
                        // 上一次请求已写满但未收到完成响应，这里补做落盘
                        File target = movePartToFinal(part, name);
                        TransferTask task = tasksByKey.get(key);
                        if (task != null) {
                            task.totalSize = total;
                            task.receivedSize = total;
                            task.file = target;
                            task.status = TransferTask.Status.DONE;
                            tasksByKey.remove(key, task);
                        }
                        markCompleted(key);
                        respondJson(exchange, 200, jsonOffset(total, total, true));
                        return;
                    }
                    if (existing == 0 && recentlyCompleted(key)) {
                        // 上次已完成落盘，但客户端没收到完成响应：直接告知完成，避免重传重复文件
                        respondJson(exchange, 200, jsonOffset(total, total, true));
                        return;
                    }
                    TransferTask task = tasksByKey.get(key);
                    if (task != null && task.status == TransferTask.Status.TRANSFERRING) {
                        task.receivedSize = existing;
                    }
                    respondJson(exchange, 200, jsonOffset(existing, total, false));
                }
            } catch (Exception e) {
                LOGGER.warn("Query upload offset failed: {}", e.getMessage());
                try { respondText(exchange, 500, "ERROR"); } catch (IOException ignored) {}
            } finally { exchange.close(); }
        }
    }

    /** 分片写入的响应结果：在锁外回写，避免持锁期间被死连接拖住 */
    private static final class ChunkOutcome {
        private final int code;
        private final String body;
        private ChunkOutcome(int code, String body) { this.code = code; this.body = body; }
    }

    /**
     * 分片上传：POST /upload?name=xx&amp;size=xx&amp;lm=xx&amp;fp=xx&amp;from=xx&amp;to=xx
     *
     * <p>区间信息同时支持 X-DevKits-Range / Content-Range 请求头与 URL 参数。iOS Safari、
     * 微信 WKWebView 等内核会丢弃 Content-Range 请求头（它本属于响应头语义），
     * 因此 URL 参数是最可靠的一路，服务端三者任一命中即可。</p>
     */
    private class UploadHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) {
            try {
                if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                    exchange.sendResponseHeaders(405, -1);
                    return;
                }
                Map<String, String> query = parseQuery(exchange.getRequestURI().getRawQuery());
                long[] range = parseRange(exchange, query);
                String name = sanitizeFileName(query.getOrDefault("name", "unnamed"));
                // start 保留 -1 表示「客户端未携带区间」，此时按半成品长度顺序追加
                long start = range[RANGE_START];
                long end = range[RANGE_END];
                long total = range[RANGE_TOTAL] > 0 ? range[RANGE_TOTAL] : parseLong(query.get("size"), 0L);
                if (total <= 0) {
                    // 兼容不携带总大小的整文件直传
                    total = Math.max(0, start) + parseContentLength(exchange);
                }
                String key = identityKey(name, total, query.get("lm"), query.get("fp"));
                ChunkOutcome outcome = receiveChunk(exchange, key, name, total, start, end,
                        query.get("olm"), query.get("fp"));
                // 上传响应一律关闭连接：iOS 上出现过请求体已完整送达、响应却回不到页面的情况，
                // 关连接能让浏览器明确收到「响应结束」，代价仅是本片一次 TCP 握手
                exchange.getResponseHeaders().set("Connection", "close");
                respondJson(exchange, outcome.code, outcome.body);
            } catch (IOException e) {
                LOGGER.warn("Receive file interrupted: {}", e.getMessage());
                // 连接断开时半成品已落盘，进度保留，等待客户端下次续传
            } finally { exchange.close(); }
        }

        private ChunkOutcome receiveChunk(HttpExchange exchange, String key, String name, long total,
                                          long start, long end, String legacyLm, String fp) throws IOException {
            Object lock = keyLocks.computeIfAbsent(key, k -> new Object());
            receiving.add(key);
            try {
                synchronized (lock) {
                    migrateLegacyPart(key, name, total, legacyLm, fp);
                    TransferTask task = findOrCreateTask(key, name, total);
                    if (task.cancelled) {
                        drainRequestBody(exchange);
                        return new ChunkOutcome(409, "CANCELLED");
                    }

                    Path part = partPath(key);
                    long existing = Files.isRegularFile(part) ? Files.size(part) : 0L;
                    if (total > 0 && existing > total) {
                        Files.deleteIfExists(part);
                        existing = 0L;
                    }
                    task.receivedSize = existing;
                    long from = start < 0 ? existing : start;

                    if (from != existing) {
                        // 客户端断点与服务端实际长度不一致：丢弃本次数据，返回真实断点，
                        // 由客户端重新对齐后续传。这里没有任何「暂停 / 恢复」状态。
                        LOGGER.info("Reject out-of-range chunk: start={}, existing={}, name={}", from, existing, name);
                        drainRequestBody(exchange);
                        return new ChunkOutcome(200, jsonOffset(existing, total, false));
                    }

                    // 只追加本片声明的长度，多余字节读掉丢弃，绝不越界写坏半成品
                    long limit = end >= from ? end - from + 1 : Long.MAX_VALUE;
                    task.status = TransferTask.Status.TRANSFERRING;
                    long beginAt = System.currentTimeMillis();
                    long appended = 0;
                    try (InputStream in = exchange.getRequestBody();
                         OutputStream out = Files.newOutputStream(part,
                                 StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
                        byte[] buffer = new byte[BUFFER_SIZE];
                        int read;
                        while ((read = in.read(buffer)) != -1) {
                            if (task.cancelled) break;
                            int use = (int) Math.min(read, limit - appended);
                            if (use > 0) {
                                out.write(buffer, 0, use);
                                appended += use;
                                task.receivedSize += use;
                            }
                            if (appended >= limit) {
                                // 收满本片后把剩余字节读干净，否则响应可能回不到客户端
                                while (in.read(buffer) != -1) { /* 丢弃多余数据 */ }
                                break;
                            }
                        }
                    }

                    long written = Files.isRegularFile(part) ? Files.size(part) : 0L;
                    task.receivedSize = written;
                    long cost = Math.max(1, System.currentTimeMillis() - beginAt);
                    boolean lastChunk = total > 0 ? written >= total : true;
                    // 小分片不逐条刷日志，每 8 MiB 打一条，便于从控制台看出真实吞吐
                    if (lastChunk || written - task.loggedSize >= 8L * 1024 * 1024) {
                        task.loggedSize = written;
                        LOGGER.info("Received chunk: {} +{} bytes in {} ms ({}), now {}/{}",
                                name, written - existing, cost, throughput(appended, cost), written, total);
                    }
                    if (task.cancelled) {
                        Files.deleteIfExists(part);
                        task.status = TransferTask.Status.CANCELLED;
                        return new ChunkOutcome(409, "CANCELLED");
                    }
                    if (total > 0 && written >= total) {
                        File target = movePartToFinal(part, name);
                        task.totalSize = total;
                        task.receivedSize = total;
                        task.file = target;
                        task.status = TransferTask.Status.DONE;
                        tasksByKey.remove(key, task);
                        markCompleted(key);
                        return new ChunkOutcome(200, jsonOffset(total, total, true));
                    }
                    if (total == 0) {
                        // 空文件：直接落成 0 字节文件
                        File target = movePartToFinal(part, name);
                        task.receivedSize = 0;
                        task.file = target;
                        task.status = TransferTask.Status.DONE;
                        tasksByKey.remove(key, task);
                        markCompleted(key);
                        return new ChunkOutcome(200, jsonOffset(0, 0, true));
                    }
                    // 未传完：半成品与进度均保留，等待客户端再次选择同一文件续传
                    return new ChunkOutcome(200, jsonOffset(written, total, false));
                }
            } finally {
                receiving.remove(key);
            }
        }

        private TransferTask findOrCreateTask(String key, String name, long total) {
            TransferTask task = tasksByKey.get(key);
            if (task != null && task.status == TransferTask.Status.TRANSFERRING) {
                if (total > 0) task.totalSize = total;
                return task;
            }
            TransferTask created = new TransferTask(taskSeq.incrementAndGet(), key, name, total);
            tasks.put(created.id, created);
            tasksByKey.put(key, created);
            return created;
        }
    }

    private File movePartToFinal(Path part, String name) throws IOException {
        File target = uniqueTarget(saveDir, name);
        for (int i = 0; i < 20; i++) {
            try {
                Files.move(part, target.toPath());
                return target;
            } catch (FileAlreadyExistsException e) {
                target = uniqueTarget(saveDir, name);
            }
        }
        throw new IOException("Can not place received file: " + name);
    }

    private Path partPath(String key) {
        return partsDir.resolve(key + PART_SUFFIX);
    }

    /**
     * 旧版本把 lastModified 计入文件身份，iPhone 上该值每次选择都变化，导致断点永远命不中。
     * 现在身份已固定；若发现按旧规则命名的半成品，就地迁移到新键，避免丢弃已上传的进度。
     */
    private void migrateLegacyPart(String key, String name, long total, String legacyLm, String fp) {
        if (partsDir == null || legacyLm == null || legacyLm.isBlank()) return;
        Path current = partPath(key);
        if (Files.isRegularFile(current)) return;
        String legacyKey = identityKey(name, total, legacyLm, fp);
        if (legacyKey.equals(key)) return;
        Path legacy = partPath(legacyKey);
        if (!Files.isRegularFile(legacy)) return;
        try {
            Files.move(legacy, current);
            LOGGER.info("Migrated legacy partial data for {}", name);
        } catch (IOException e) {
            LOGGER.warn("Migrate legacy partial data failed: {}", e.getMessage());
        }
    }

    private void markCompleted(String key) {
        if (completedAt.size() > 256) completedAt.clear();
        completedAt.put(key, System.currentTimeMillis());
    }

    private boolean recentlyCompleted(String key) {
        Long time = completedAt.get(key);
        if (time == null) return false;
        if (System.currentTimeMillis() - time > COMPLETE_CACHE_MS) {
            completedAt.remove(key);
            return false;
        }
        return true;
    }

    /** 文件身份：名称 + 大小 + 最后修改时间 + 首尾内容指纹，只有完全相同的文件才能续传 */
    private static String identityKey(String name, long size, String lastModified, String fingerprint) {
        String raw = name + "|" + size + "|" + (lastModified == null ? "0" : lastModified)
                + "|" + (fingerprint == null ? "" : fingerprint);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            return Integer.toHexString(raw.hashCode());
        }
    }

    private static Map<String, String> parseQuery(String rawQuery) {
        Map<String, String> params = new HashMap<>();
        if (rawQuery == null || rawQuery.isBlank()) return params;
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            String key = eq > 0 ? pair.substring(0, eq) : pair;
            String value = eq > 0 ? pair.substring(eq + 1) : "";
            params.put(URLDecoder.decode(key, StandardCharsets.UTF_8),
                    URLDecoder.decode(value, StandardCharsets.UTF_8));
        }
        return params;
    }

    private static long parseLong(String value, long defaultValue) {
        if (value == null) return defaultValue;
        try { return Long.parseLong(value.trim()); } catch (NumberFormatException ignored) { return defaultValue; }
    }

    private long parseContentLength(HttpExchange exchange) {
        return parseLong(exchange.getRequestHeaders().getFirst("Content-Length"), 0L);
    }

    /**
     * 解析分片区间。优先读自定义头 X-DevKits-Range，其次 Content-Range，
     * 最后用 URL 参数 from/to/size 兜底。缺失项返回 -1。
     */
    private static long[] parseRange(HttpExchange exchange, Map<String, String> query) {
        long[] result = new long[]{-1, -1, -1};
        String header = exchange.getRequestHeaders().getFirst("X-DevKits-Range");
        if (header == null || header.isBlank()) {
            header = exchange.getRequestHeaders().getFirst("Content-Range");
        }
        if (header != null && !header.isBlank()) {
            try {
                String body = header.trim();
                if (body.startsWith("bytes ")) body = body.substring(6);
                int slash = body.indexOf('/');
                if (slash > 0) {
                    String rangePart = body.substring(0, slash);
                    int dash = rangePart.indexOf('-');
                    if (dash > 0) {
                        result[RANGE_START] = Long.parseLong(rangePart.substring(0, dash));
                        String endPart = rangePart.substring(dash + 1);
                        if (!endPart.isBlank()) result[RANGE_END] = Long.parseLong(endPart);
                    }
                    String totalPart = body.substring(slash + 1);
                    if (!"*".equals(totalPart)) result[RANGE_TOTAL] = Long.parseLong(totalPart);
                }
            } catch (NumberFormatException ignored) {}
        }
        if (result[RANGE_START] < 0) result[RANGE_START] = parseLong(query.get("from"), -1L);
        if (result[RANGE_END] < 0) result[RANGE_END] = parseLong(query.get("to"), -1L);
        if (result[RANGE_TOTAL] <= 0) result[RANGE_TOTAL] = parseLong(query.get("size"), -1L);
        return result;
    }

    private static void drainRequestBody(HttpExchange exchange) {
        try (InputStream in = exchange.getRequestBody()) {
            byte[] buffer = new byte[4096];
            while (in.read(buffer) != -1) { /* 丢弃，让客户端重新对齐断点 */ }
        } catch (IOException ignored) {}
    }

    private static String jsonOffset(long offset, long total, boolean done) {
        return "{\"offset\":" + offset + ",\"total\":" + total + ",\"done\":" + done + "}";
    }

    /** 便于从控制台直接看出真实吞吐，例如 1.2 MB/s */
    private static String throughput(long bytes, long millis) {
        double seconds = Math.max(0.001, millis / 1000.0);
        long kb = Math.round((bytes / 1024.0) / seconds);
        if (kb >= 1024) return (kb / 1024) + "." + ((kb % 1024) * 10 / 1024) + " MB/s";
        return kb + " KB/s";
    }

    private static void respondJson(HttpExchange exchange, int code, String json) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        respondText(exchange, code, json);
    }

    private static void respondText(HttpExchange exchange, int code, String text) throws IOException {
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(code, body.length);
        try (OutputStream os = exchange.getResponseBody()) { os.write(body); }
    }

    private static String sanitizeFileName(String name) {
        if (name == null || name.isBlank()) return "unnamed";
        String cleaned = name.replaceAll("[\\\\/:*?\\\"<>|\\p{Cntrl}]", "_").trim();
        if (cleaned.length() > 150) {
            String ext = "";
            int dot = cleaned.lastIndexOf('.');
            if (dot > 0) ext = cleaned.substring(dot);
            cleaned = cleaned.substring(0, 150 - ext.length()) + ext;
        }
        return cleaned.isBlank() ? "unnamed" : cleaned;
    }

    private static File uniqueTarget(File dir, String name) {
        File target = new File(dir, name);
        if (!target.exists()) return target;
        String base = name;
        String ext = "";
        int dot = name.lastIndexOf('.');
        if (dot > 0) { base = name.substring(0, dot); ext = name.substring(dot); }
        int seq = 1;
        while (target.exists()) target = new File(dir, base + "(" + seq++ + ")" + ext);
        return target;
    }

    /** 传输任务（仅用于界面展示，不参与续传控制） */
    public static class TransferTask {
        private final int id;
        private final String key;
        private volatile String fileName;
        private volatile long totalSize;
        private volatile long receivedSize;
        private volatile Status status = Status.TRANSFERRING;
        private volatile File file;
        private volatile boolean cancelled;
        /** 上次打印进度日志时的已接收长度 */
        private volatile long loggedSize;

        private TransferTask(int id, String key, String fileName, long totalSize) {
            this.id = id;
            this.key = key;
            this.fileName = fileName;
            this.totalSize = totalSize;
        }

        public int getId() { return id; }
        public String getKey() { return key; }
        public String getFileName() { return fileName; }
        public long getTotalSize() { return totalSize; }
        public long getReceivedSize() { return receivedSize; }
        public Status getStatus() { return status; }
        public File getFile() { return file; }
        public boolean isCancelled() { return cancelled; }

        public void cancel() { this.cancelled = true; this.status = Status.CANCELLED; }

        public float getProgress() {
            if (status == Status.DONE) return 1f;
            if (totalSize <= 0) return 0f;
            return (float) Math.min(1.0, receivedSize / (double) totalSize);
        }

        /** 服务端没有暂停 / 恢复状态，未完成的任务始终保持「传输中」并保留已接收进度 */
        public enum Status { TRANSFERRING, DONE, FAILED, CANCELLED }
    }
}
