package com.cs536.smartglassstream;

import android.Manifest;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.*;
import android.hardware.camera2.*;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;
import android.view.Surface;
import android.view.TextureView;
import android.widget.TextView;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import okhttp3.*;

public class StreamerActivity extends AppCompatActivity {

    private static final String TAG = "EcoLensGlass";
    private static final int PERM_CODE = 100;
    private static final String PREFS = "ecolens";
    private static final String DEFAULT_SERVER = "192.168.137.1";
    private static final int SERVER_PORT = 5000;
    private static final double STALE_SECONDS = 8;

    private TextureView textureView;
    private TextView tvStatus;
    private OverlayView overlayView;

    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private ImageReader imageReader;
    private HandlerThread backgroundThread;
    private Handler backgroundHandler;
    private int camW = 640, camH = 480;

    private String server;
    private final OkHttpClient http = new OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build();
    private final ExecutorService uploader = Executors.newSingleThreadExecutor();
    private final AtomicBoolean uploading = new AtomicBoolean(false);
    private volatile String mode = "running";   // set from the laptop: running | paused | stopped
    private long fpsWindowStart = 0;
    private int fpsFrames = 0;
    private float fps = 0;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_streamer);
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        textureView = findViewById(R.id.textureView);
        tvStatus    = findViewById(R.id.tvStatus);
        overlayView = findViewById(R.id.overlayView);

        server = resolveServer();
        tvStatus.setText("Connecting to " + server + "...");

        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED)
            ActivityCompat.requestPermissions(this, new String[]{Manifest.permission.CAMERA}, PERM_CODE);
        else
            startCamera();
    }

    // Server can be set once via: adb shell am start -n .../.StreamerActivity --es server <laptop-ip>
    private String resolveServer() {
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        String fromIntent = getIntent().getStringExtra("server");
        if (fromIntent != null && !fromIntent.trim().isEmpty())
            prefs.edit().putString("server", fromIntent.trim()).apply();
        return prefs.getString("server", DEFAULT_SERVER);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] p, int[] r) {
        super.onRequestPermissionsResult(code, p, r);
        if (code == PERM_CODE && r.length > 0 && r[0] == PackageManager.PERMISSION_GRANTED) startCamera();
    }

    // ── Camera ──────────────────────────────────────────────────────────────

    private void startCamera() {
        backgroundThread = new HandlerThread("CamBg");
        backgroundThread.start();
        backgroundHandler = new Handler(backgroundThread.getLooper());
        if (textureView.isAvailable()) openCamera();
        else textureView.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            public void onSurfaceTextureAvailable(SurfaceTexture s, int w, int h) { openCamera(); }
            public void onSurfaceTextureSizeChanged(SurfaceTexture s, int w, int h) {}
            public boolean onSurfaceTextureDestroyed(SurfaceTexture s) { return true; }
            public void onSurfaceTextureUpdated(SurfaceTexture s) {}
        });
    }

    private void openCamera() {
        CameraManager mgr = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
        try {
            String id = mgr.getCameraIdList()[0];
            StreamConfigurationMap map = mgr.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size chosen = chooseSize(map.getOutputSizes(ImageFormat.YUV_420_888));
            camW = chosen.getWidth(); camH = chosen.getHeight();
            imageReader = ImageReader.newInstance(camW, camH, ImageFormat.YUV_420_888, 2);
            imageReader.setOnImageAvailableListener(imageListener, backgroundHandler);
            if (ActivityCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                    != PackageManager.PERMISSION_GRANTED) return;
            mgr.openCamera(id, stateCallback, backgroundHandler);
        } catch (CameraAccessException e) { Log.e(TAG, "openCamera", e); }
    }

    private Size chooseSize(Size[] sizes) {
        for (Size s : sizes) if (s.getWidth() == 640 && s.getHeight() == 480) return s;
        Size best = sizes[sizes.length - 1];
        for (Size s : sizes)
            if (s.getWidth() <= 1280 && s.getWidth() * s.getHeight() > best.getWidth() * best.getHeight())
                best = s;
        return best;
    }

    private final CameraDevice.StateCallback stateCallback = new CameraDevice.StateCallback() {
        public void onOpened(CameraDevice cam) { cameraDevice = cam; createSession(); }
        public void onDisconnected(CameraDevice cam) { cam.close(); }
        public void onError(CameraDevice cam, int e) { cam.close(); }
    };

    private void createSession() {
        try {
            SurfaceTexture tex = textureView.getSurfaceTexture();
            tex.setDefaultBufferSize(camW, camH);
            Surface preview = new Surface(tex);
            Surface capture = imageReader.getSurface();
            cameraDevice.createCaptureSession(Arrays.asList(preview, capture),
                    new CameraCaptureSession.StateCallback() {
                        public void onConfigured(CameraCaptureSession s) {
                            captureSession = s;
                            try {
                                CaptureRequest.Builder req = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                                req.addTarget(preview);
                                req.addTarget(capture);
                                req.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
                                s.setRepeatingRequest(req.build(), null, backgroundHandler);
                            } catch (CameraAccessException e) { Log.e(TAG, "capture", e); }
                        }
                        public void onConfigureFailed(CameraCaptureSession s) {}
                    }, backgroundHandler);
        } catch (CameraAccessException e) { Log.e(TAG, "createSession", e); }
    }

    // ── Send frames to laptop, draw what comes back ─────────────────────────

    // Only encode a frame when the previous upload has finished, so we never queue stale frames.
    private final ImageReader.OnImageAvailableListener imageListener = reader -> {
        Image img = reader.acquireLatestImage();
        if (img == null) return;
        try {
            if (!uploading.compareAndSet(false, true)) return;
            if ("stopped".equals(mode)) {
                uploader.execute(this::pollStatus);     // stopped: send no video, just wait for Start
                return;
            }
            try {
                byte[] jpeg = yuvToJpeg(img);
                uploader.execute(() -> upload(jpeg));
            } catch (RuntimeException e) {
                uploading.set(false);
                Log.e(TAG, "encode", e);
            }
        } finally { img.close(); }
    };

    private void upload(byte[] jpeg) {
        try {
            Request req = new Request.Builder()
                    .url("http://" + server + ":" + SERVER_PORT + "/frame")
                    .post(RequestBody.create(jpeg, MediaType.parse("image/jpeg")))
                    .build();
            try (Response resp = http.newCall(req).execute()) {
                if (!resp.isSuccessful()) throw new IOException("HTTP " + resp.code());
                applyDetections(new JSONObject(resp.body().string()));
            }
            countFrame();
        } catch (Exception e) {
            Log.w(TAG, "upload failed: " + e.getMessage());
            runOnUiThread(() -> {
                overlayView.clear();
                tvStatus.setText("Laptop " + server + " unreachable");
            });
            SystemClock.sleep(1000);
        } finally {
            uploading.set(false);
        }
    }

    private void pollStatus() {
        try {
            Request req = new Request.Builder()
                    .url("http://" + server + ":" + SERVER_PORT + "/detections").build();
            try (Response resp = http.newCall(req).execute()) {
                if (!resp.isSuccessful()) throw new IOException("HTTP " + resp.code());
                applyDetections(new JSONObject(resp.body().string()));
            }
        } catch (Exception e) {
            runOnUiThread(() -> tvStatus.setText("Laptop " + server + " unreachable"));
        } finally {
            SystemClock.sleep(1000);
            uploading.set(false);
        }
    }

    private void applyDetections(JSONObject d) throws JSONException {
        mode = d.optString("mode", "running");
        double age = d.optDouble("age", Double.NaN);
        boolean fresh = !Double.isNaN(age) && age < STALE_SECONDS;
        List<OverlayView.Item> items = new ArrayList<>();
        JSONArray arr = d.optJSONArray("items");
        if (fresh && arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                JSONArray b = o.getJSONArray("box");
                OverlayView.Item it = new OverlayView.Item();
                it.normBox = new RectF((float) b.getDouble(0), (float) b.getDouble(1),
                        (float) b.getDouble(2), (float) b.getDouble(3));
                it.label = o.optString("label", "Item");
                List<String[]> parts = new ArrayList<>();
                JSONArray pa = o.optJSONArray("parts");
                if (pa != null) {
                    for (int j = 0; j < pa.length(); j++) {
                        JSONObject p = pa.getJSONObject(j);
                        parts.add(new String[]{p.optString("name"), p.optString("category")});
                    }
                }
                if (parts.size() > 1) {
                    it.category = "";
                    it.subParts = parts;
                } else {
                    it.category = parts.isEmpty() ? "GENERAL WASTE" : parts.get(0)[1];
                    it.subParts = null;
                }
                items.add(it);
            }
        }
        String err = d.optString("error", "");
        long latency = d.optLong("latency_ms", 0);
        String status = "stopped".equals(mode) ? "STOPPED - press Start on the phone"
                : "paused".equals(mode) ? "PAUSED"
                : !err.isEmpty() ? err
                : Double.isNaN(age) ? "Connected - waiting for AI..."
                : String.format(Locale.US, "%.0f fps  |  AI %d ms", fps, latency);
        runOnUiThread(() -> {
            overlayView.setItems(items);
            tvStatus.setText(status);
        });
    }

    private void countFrame() {
        long now = SystemClock.elapsedRealtime();
        if (fpsWindowStart == 0) fpsWindowStart = now;
        fpsFrames++;
        if (now - fpsWindowStart >= 1000) {
            fps = fpsFrames * 1000f / (now - fpsWindowStart);
            fpsFrames = 0;
            fpsWindowStart = now;
        }
    }

    private byte[] yuvToJpeg(Image img) {
        int w = img.getWidth(), h = img.getHeight();
        Image.Plane[] planes = img.getPlanes();
        ByteBuffer yBuf = planes[0].getBuffer(), uBuf = planes[1].getBuffer(), vBuf = planes[2].getBuffer();
        int yStride = planes[0].getRowStride(), uvStride = planes[1].getRowStride(), uvPixel = planes[1].getPixelStride();
        byte[] nv21 = new byte[w * h * 3 / 2];
        for (int row = 0; row < h; row++) { yBuf.position(row * yStride); yBuf.get(nv21, row * w, w); }
        int uvOff = w * h;
        for (int row = 0; row < h / 2; row++)
            for (int col = 0; col < w / 2; col++) {
                int src = row * uvStride + col * uvPixel;
                nv21[uvOff + row * w + col * 2]     = vBuf.get(src);
                nv21[uvOff + row * w + col * 2 + 1] = uBuf.get(src);
            }
        YuvImage yuv = new YuvImage(nv21, ImageFormat.NV21, w, h, null);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        yuv.compressToJpeg(new Rect(0, 0, w, h), 70, out);
        return out.toByteArray();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        try { if (captureSession != null) captureSession.close(); } catch (Exception ignored) {}
        try { if (cameraDevice   != null) cameraDevice.close();   } catch (Exception ignored) {}
        try { if (imageReader    != null) imageReader.close();     } catch (Exception ignored) {}
        uploader.shutdownNow();
        if (backgroundThread != null) backgroundThread.quitSafely();
    }
}
