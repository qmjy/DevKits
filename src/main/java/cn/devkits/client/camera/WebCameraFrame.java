package cn.devkits.client.camera;

import com.github.sarxos.webcam.Webcam;
import com.github.sarxos.webcam.WebcamDiscoveryEvent;
import com.github.sarxos.webcam.WebcamDiscoveryListener;
import com.github.sarxos.webcam.WebcamPanel;
import com.github.sarxos.webcam.WebcamPicker;
import com.github.sarxos.webcam.WebcamResolution;
import cn.devkits.client.tray.frame.DKAbstractFrame;
import cn.devkits.client.util.DKSysUIUtil;

import javax.imageio.ImageIO;
import javax.swing.Icon;
import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JMenu;
import javax.swing.JMenuBar;
import javax.swing.JMenuItem;
import javax.swing.JOptionPane;
import javax.swing.JToolBar;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import java.awt.*;
import java.awt.event.ItemEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

import jiconfont.icons.font_awesome.FontAwesome;
import jiconfont.swing.IconFontSwing;

/**
 * 本地摄像头实时预览窗口
 *
 * @author Shaofeng Liu
 * @since 2021/11/7
 */
public class WebCameraFrame extends DKAbstractFrame implements WebcamDiscoveryListener {

    private static final Dimension CAMERA_DIMENSION = WebcamResolution.VGA.getSize();
    private static final SimpleDateFormat FILE_NAME_FORMAT = new SimpleDateFormat("yyyyMMdd_HHmmss");

    private transient Webcam webcam = null;
    private WebcamPanel webCamPanel = null;
    private WebcamPicker devicePicker = null;
    private JLabel placeholderLabel = null;

    public WebCameraFrame() {
        super(DKSysUIUtil.getLocale("CAMERA"), (int) CAMERA_DIMENSION.getWidth(), (int) CAMERA_DIMENSION.getHeight());
        createMenubar();

        initUI(getDKPane());
        initListener();
    }

    private void createMenubar() {
        JMenuBar mb = new JMenuBar();
        JMenu fileMenu = new JMenu(DKSysUIUtil.getLocale("COMMON_MENU_FILE"));

        JMenuItem quitMenuItem = new JMenuItem(DKSysUIUtil.getLocale("COMMON_MENU_QUIT"));
        Icon quitIcon = IconFontSwing.buildIcon(FontAwesome.SIGN_OUT, 16, new Color(50, 50, 50));
        quitMenuItem.setIcon(quitIcon);
        quitMenuItem.addActionListener(e -> this.dispose());
        fileMenu.add(quitMenuItem);

        mb.add(fileMenu);

        mb.add(new JMenu("设备"));
        mb.add(new JMenu("选项"));
        mb.add(new JMenu("捕捉"));
        setJMenuBar(mb);
    }

    private JToolBar createToolbar() {
        JToolBar jToolBar = new JToolBar();
        jToolBar.setFloatable(false);
        jToolBar.setLayout(new FlowLayout(FlowLayout.LEFT, 5, 2));

        // 摄像头设备选择下拉框
        devicePicker = new WebcamPicker();
        devicePicker.setPreferredSize(new Dimension(240, 24));
        jToolBar.add(devicePicker);

        // 拍照按钮
        Icon cameraIcon = IconFontSwing.buildIcon(FontAwesome.CAMERA, 16, new Color(50, 50, 50));
        JButton cameraBtn = new JButton(cameraIcon);
        cameraBtn.setToolTipText(DKSysUIUtil.getLocale("CAMERA"));
        cameraBtn.setFocusable(false);
        cameraBtn.addActionListener(e -> captureImage());
        jToolBar.add(cameraBtn);

        return jToolBar;
    }

    @Override
    protected void initUI(Container rootContainer) {
        rootContainer.add(createToolbar(), BorderLayout.PAGE_START);

        // 默认选中第一个可用摄像头
        webcam = devicePicker.getSelectedWebcam();
        if (webcam == null) {
            showNoCameraPlaceholder(rootContainer);
        } else {
            startPreview(rootContainer, webcam);
        }
    }

    /**
     * 在中心区域展示摄像头实时画面，并在后台线程启动预览
     */
    private void startPreview(Container rootContainer, Webcam newWebcam) {
        newWebcam.setViewSize(CAMERA_DIMENSION);
        webCamPanel = new WebcamPanel(newWebcam, false);
        webCamPanel.setFPSDisplayed(true);
        webCamPanel.setImageSizeDisplayed(true);
        rootContainer.add(webCamPanel, BorderLayout.CENTER);
        rootContainer.revalidate();
        rootContainer.repaint();

        Thread starter = new Thread(() -> webCamPanel.start());
        starter.setName("webcam-preview-starter");
        starter.setDaemon(true);
        starter.setUncaughtExceptionHandler((t, e) -> JOptionPane.showMessageDialog(this,
                "Camera start failed: " + e.getMessage(), "Error", JOptionPane.ERROR_MESSAGE));
        starter.start();
    }

    /**
     * 未检测到摄像头设备时的占位提示
     */
    private void showNoCameraPlaceholder(Container rootContainer) {
        Icon warnIcon = IconFontSwing.buildIcon(FontAwesome.VIDEO_CAMERA, 48, new Color(150, 150, 150));
        placeholderLabel = new JLabel(DKSysUIUtil.getLocale("NO_CAMERA_FOUND"), warnIcon, SwingConstants.CENTER);
        placeholderLabel.setVerticalTextPosition(SwingConstants.BOTTOM);
        placeholderLabel.setHorizontalTextPosition(SwingConstants.CENTER);
        rootContainer.add(placeholderLabel, BorderLayout.CENTER);
        setCaptureBtnEnabled(false);
    }

    private void setCaptureBtnEnabled(boolean enabled) {
        for (Component comp : getCaptureButtons()) {
            comp.setEnabled(enabled);
        }
    }

    private List<Component> getCaptureButtons() {
        List<Component> buttons = new ArrayList<>();
        for (Component comp : getRootPane().getContentPane().getComponents()) {
            if (comp instanceof JToolBar) {
                for (Component child : ((JToolBar) comp).getComponents()) {
                    if (child instanceof JButton) {
                        buttons.add(child);
                    }
                }
            }
        }
        return buttons;
    }

    /**
     * 拍照并保存为本地图片
     */
    private void captureImage() {
        if (webcam == null || !webcam.isOpen()) {
            return;
        }
        BufferedImage image = webcam.getImage();
        if (image == null) {
            JOptionPane.showMessageDialog(this, "Capture failed, please try again!", "Error", JOptionPane.ERROR_MESSAGE);
            return;
        }
        File dir = new File(System.getProperty("user.home"), "Pictures");
        if (!dir.exists() && !dir.mkdirs()) {
            dir = new File(System.getProperty("user.home"));
        }
        File output = new File(dir, "camera_" + FILE_NAME_FORMAT.format(new Date()) + ".jpg");
        try {
            ImageIO.write(image, "jpg", output);
            JOptionPane.showMessageDialog(this, "Saved to: " + output.getAbsolutePath(),
                    DKSysUIUtil.getLocale("CAMERA"), JOptionPane.INFORMATION_MESSAGE);
        } catch (IOException e) {
            JOptionPane.showMessageDialog(this, "Save failed: " + e.getMessage(), "Error", JOptionPane.ERROR_MESSAGE);
        }
    }

    @Override
    protected void initListener() {
        Webcam.addDiscoveryListener(this);

        // 切换摄像头设备
        devicePicker.addItemListener(e -> {
            if (e.getStateChange() != ItemEvent.SELECTED) {
                return;
            }
            Webcam selected = (Webcam) e.getItem();
            if (selected == webcam) {
                return;
            }
            Container content = getRootPane().getContentPane();
            stopPreview();
            if (webcam != null) {
                webcam.close();
            }
            webcam = selected;
            if (webcam == null) {
                showNoCameraPlaceholder(content);
            } else {
                if (placeholderLabel != null) {
                    content.remove(placeholderLabel);
                    placeholderLabel = null;
                    setCaptureBtnEnabled(true);
                }
                startPreview(content, webcam);
            }
        });

        // 窗口关闭时释放摄像头，最小化时暂停预览
        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosed(WindowEvent e) {
                stopPreview();
                if (webcam != null) {
                    webcam.close();
                }
            }

            @Override
            public void windowIconified(WindowEvent e) {
                if (webCamPanel != null) {
                    webCamPanel.pause();
                }
            }

            @Override
            public void windowDeiconified(WindowEvent e) {
                if (webCamPanel != null) {
                    webCamPanel.resume();
                }
            }
        });
    }

    private void stopPreview() {
        if (webCamPanel != null) {
            getRootPane().getContentPane().remove(webCamPanel);
            webCamPanel.stop();
            webCamPanel = null;
        }
    }

    @Override
    public void webcamFound(WebcamDiscoveryEvent event) {
        if (devicePicker != null) {
            SwingUtilities.invokeLater(() -> devicePicker.addItem(event.getWebcam()));
        }
    }

    @Override
    public void webcamGone(WebcamDiscoveryEvent event) {
        if (devicePicker != null) {
            SwingUtilities.invokeLater(() -> devicePicker.removeItem(event.getWebcam()));
        }
    }
}
