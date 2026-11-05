package com.cs536.smartglassstream;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.graphics.YuvImage;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.util.Size;
import android.view.Surface;
import android.view.TextureView;
import android.widget.TextView;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

public class StreamerActivity extends AppCompatActivity {

    private static final String TAG = "GlassStream";
    private static final int PORT = 8080;
    private static final int PERM_CODE = 100;

    private TextureView textureView;
    private TextView tvStatus;

    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private ImageReader imageReader;
    private HandlerThread backgroundThread;
    private Handler backgroundHandler;

    private ServerSocket serverSocket;
    private final AtomicReference<byte[]> latestFrame = new AtomicReference<>();
    private final List<OutputStream> clients = new CopyOnWriteArrayList<>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_streamer);
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        textureView = findViewById(R.id.textureView);
        tvStatus = findViewById(R.id.tvStatus);

        startMjpegServer();

        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this,
                    new String[]{Manifest.permission.CAMERA}, PERM_CODE);
        } else {
            startCamera();
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code == PERM_CODE && results.length > 0
                && results[0] == PackageManager.PERMISSION_GRANTED) {
            startCamera();
        } else {
            runOnUiThread(() -> tvStatus.setText("Camera permission denied"));
        }
    }

    private void startCamera() {
        startBackgroundThread();
        if (textureView.isAvailable()) {
            openCamera();
        } else {
            textureView.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
                public void onSurfaceTextureAvailable(SurfaceTexture s, int w, int h) { openCamera(); }
                public void onSurfaceTextureSizeChanged(SurfaceTexture s, int w, int h) {}
                public boolean onSurfaceTextureDestroyed(SurfaceTexture s) { return true; }
                public void onSurfaceTextureUpdated(SurfaceTexture s) {}
            });
        }
    }

    private void startBackgroundThread() {
        backgroundThread = new HandlerThread("CamBg");
        backgroundThread.start();
        backgroundHandler = new Handler(backgroundThread.getLooper());
    }

    private void openCamera() {
        CameraManager mgr = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
        try {
            String camId = mgr.getCameraIdList()[0];
            StreamConfigurationMap map = mgr.getCameraCharacteristics(camId)
                    .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size[] sizes = map.getOutputSizes(ImageFormat.YUV_420_888);
            Size chosen = chooseSize(sizes);

            imageReader = ImageReader.newInstance(chosen.getWidth(), chosen.getHeight(),
                    ImageFormat.YUV_420_888, 2);
            imageReader.setOnImageAvailableListener(imageListener, backgroundHandler);

            if (ActivityCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                    != PackageManager.PERMISSION_GRANTED) return;
            mgr.openCamera(camId, cameraStateCallback, backgroundHandler);
        } catch (CameraAccessException e) {
            Log.e(TAG, "openCamera error", e);
        }
    }

    private Size chooseSize(Size[] sizes) {
        for (Size s : sizes) {
            if (s.getWidth() == 640 && s.getHeight() == 480) return s;
        }
        // Pick smallest size under 1280x720
        Size best = sizes[sizes.length - 1];
        for (Size s : sizes) {
            if (s.getWidth() <= 1280 && s.getWidth() * s.getHeight() > best.getWidth() * best.getHeight()) {
                best = s;
            }
        }
        return best;
    }

    private final CameraDevice.StateCallback cameraStateCallback = new CameraDevice.StateCallback() {
        @Override public void onOpened(CameraDevice cam) {
            cameraDevice = cam;
            createSession();
        }
        @Override public void onDisconnected(CameraDevice cam) { cam.close(); }
        @Override public void onError(CameraDevice cam, int err) { cam.close(); }
    };

    private void createSession() {
        try {
            SurfaceTexture tex = textureView.getSurfaceTexture();
            tex.setDefaultBufferSize(640, 480);
            Surface preview = new Surface(tex);
            Surface capture = imageReader.getSurface();

            cameraDevice.createCaptureSession(Arrays.asList(preview, capture),
                    new CameraCaptureSession.StateCallback() {
                        @Override public void onConfigured(CameraCaptureSession session) {
                            captureSession = session;
                            try {
                                CaptureRequest.Builder req =
                                        cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                                req.addTarget(preview);
                                req.addTarget(capture);
                                req.set(CaptureRequest.CONTROL_AF_MODE,
                                        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
                                session.setRepeatingRequest(req.build(), null, backgroundHandler);
                                showUrl();
                            } catch (CameraAccessException e) {
                                Log.e(TAG, "capture error", e);
                            }
                        }
                        @Override public void onConfigureFailed(CameraCaptureSession s) {
                            runOnUiThread(() -> tvStatus.setText("Camera session failed"));
                        }
                    }, backgroundHandler);
        } catch (CameraAccessException e) {
            Log.e(TAG, "createSession error", e);
        }
    }

    private final ImageReader.OnImageAvailableListener imageListener = reader -> {
        Image img = reader.acquireLatestImage();
        if (img == null) return;
        try {
            byte[] jpeg = yuvToJpeg(img);
            latestFrame.set(jpeg);
            pushToClients(jpeg);
        } finally {
            img.close();
        }
    };

    private byte[] yuvToJpeg(Image img) {
        int w = img.getWidth(), h = img.getHeight();
        Image.Plane[] planes = img.getPlanes();
        ByteBuffer yBuf = planes[0].getBuffer();
        ByteBuffer uBuf = planes[1].getBuffer();
        ByteBuffer vBuf = planes[2].getBuffer();
        int yStride = planes[0].getRowStride();
        int uvStride = planes[1].getRowStride();
        int uvPixel = planes[1].getPixelStride();

        byte[] nv21 = new byte[w * h * 3 / 2];
        // Y plane
        for (int row = 0; row < h; row++) {
            yBuf.position(row * yStride);
            yBuf.get(nv21, row * w, w);
        }
        // VU interleaved
        int uvOff = w * h;
        for (int row = 0; row < h / 2; row++) {
            for (int col = 0; col < w / 2; col++) {
                int srcIdx = row * uvStride + col * uvPixel;
                nv21[uvOff + row * w + col * 2] = vBuf.get(srcIdx);
                nv21[uvOff + row * w + col * 2 + 1] = uBuf.get(srcIdx);
            }
        }
        YuvImage yuv = new YuvImage(nv21, ImageFormat.NV21, w, h, null);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        yuv.compressToJpeg(new Rect(0, 0, w, h), 70, out);
        return out.toByteArray();
    }

    private void startMjpegServer() {
        new Thread(() -> {
            try {
                serverSocket = new ServerSocket(PORT);
                while (!serverSocket.isClosed()) {
                    Socket client = serverSocket.accept();
                    handleClient(client);
                }
            } catch (IOException e) {
                Log.e(TAG, "Server error", e);
            }
        }, "MjpegServer").start();
    }

    private void handleClient(Socket client) {
        new Thread(() -> {
            try {
                OutputStream out = client.getOutputStream();
                String header = "HTTP/1.1 200 OK\r\n"
                        + "Content-Type: multipart/x-mixed-replace; boundary=frame\r\n\r\n";
                out.write(header.getBytes());
                out.flush();
                clients.add(out);
            } catch (IOException e) {
                Log.w(TAG, "Client connect failed");
            }
        }, "ClientInit").start();
    }

    private void pushToClients(byte[] jpeg) {
        if (clients.isEmpty()) return;
        String partHeader = "--frame\r\nContent-Type: image/jpeg\r\nContent-Length: "
                + jpeg.length + "\r\n\r\n";
        byte[] ph = partHeader.getBytes();
        List<OutputStream> dead = new ArrayList<>();
        for (OutputStream out : clients) {
            try {
                out.write(ph);
                out.write(jpeg);
                out.write("\r\n".getBytes());
                out.flush();
            } catch (IOException e) {
                dead.add(out);
            }
        }
        clients.removeAll(dead);
    }

    private void showUrl() {
        String ip = getWifiIp();
        runOnUiThread(() -> tvStatus.setText(
                "Streaming at http://" + ip + ":" + PORT + "\nClients: " + clients.size()));
    }

    private String getWifiIp() {
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces.hasMoreElements()) {
                NetworkInterface iface = ifaces.nextElement();
                if (!iface.getName().startsWith("wlan")) continue;
                Enumeration<InetAddress> addrs = iface.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "IP error", e);
        }
        return "unknown";
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        try { if (captureSession != null) captureSession.close(); } catch (Exception ignored) {}
        try { if (cameraDevice != null) cameraDevice.close(); } catch (Exception ignored) {}
        try { if (imageReader != null) imageReader.close(); } catch (Exception ignored) {}
        try { if (serverSocket != null) serverSocket.close(); } catch (Exception ignored) {}
        if (backgroundThread != null) backgroundThread.quitSafely();
    }
}
