package com.cs536.smartglassstream;

import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.util.Log;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.appcompat.app.AppCompatActivity;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

public class EcoLensActivity extends AppCompatActivity {

    private static final String TAG = "EcoLens";
    private static final String GLASSES_STREAM_URL = "http://192.168.4.88:8080";
    private static final String GEMINI_API_KEY = BuildConfig.GEMINI_API_KEY;
    private static final String GEMINI_URL =
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash:generateContent?key=";

    private TextView tvCategory, tvInstructions, tvStatus, tvScanStatus;
    private Button btnScan;
    private LinearLayout scanOverlay, resultCard;
    private View statusArea;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final OkHttpClient httpClient = new OkHttpClient.Builder()
            .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
            .build();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_ecolens);
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        tvCategory    = findViewById(R.id.tvCategory);
        tvInstructions= findViewById(R.id.tvInstructions);
        tvStatus      = findViewById(R.id.tvStatus);
        tvScanStatus  = findViewById(R.id.tvScanStatus);
        scanOverlay   = findViewById(R.id.scanOverlay);
        resultCard    = findViewById(R.id.resultCard);
        statusArea    = findViewById(R.id.statusArea);
        btnScan       = findViewById(R.id.btnScan);

        btnScan.setOnClickListener(v -> scan());
    }

    private void scan() {
        btnScan.setEnabled(false);
        scanOverlay.setVisibility(View.VISIBLE);
        resultCard.setVisibility(View.GONE);
        tvCategory.setText("");
        tvInstructions.setText("");
        setStatus("Grabbing frame from glasses...");

        executor.execute(() -> {
            try {
                byte[] jpeg = grabFrameFromStream();
                if (jpeg == null) {
                    showResult("❌ Could not grab frame.\nMake sure the glasses STREAM is running.", "", false);
                    return;
                }
                setStatus("Sending to Gemini AI... (~10s)");
                String result = callGemini(GEMINI_API_KEY, jpeg);
                parseAndShow(result);
            } catch (Exception e) {
                Log.e(TAG, "Scan error", e);
                showResult("❌ Error: " + e.getMessage(), "", false);
            } finally {
                mainHandler.post(() -> {
                    btnScan.setEnabled(true);
                    scanOverlay.setVisibility(View.GONE);
                    setStatus("Point glasses camera at a waste item,\nthen press SCAN");
                });
            }
        });
    }

    private void setStatus(String msg) {
        mainHandler.post(() -> tvScanStatus.setText(msg));
    }

    private byte[] grabFrameFromStream() {
        // Fetch a single JPEG from the MJPEG stream
        try {
            URL url = new URL(GLASSES_STREAM_URL);
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(8000);
            conn.connect();

            InputStream in = conn.getInputStream();
            byte[] buffer = new byte[65536];
            ByteArrayOutputStream buf = new ByteArrayOutputStream();

            // Read until we find a complete JPEG (starts with FFD8, ends with FFD9)
            int b, prev = -1;
            boolean inJpeg = false;
            long deadline = System.currentTimeMillis() + 6000;

            while (System.currentTimeMillis() < deadline) {
                b = in.read();
                if (b < 0) break;
                if (!inJpeg) {
                    if (prev == 0xFF && b == 0xD8) {
                        inJpeg = true;
                        buf.write(0xFF);
                        buf.write(0xD8);
                    }
                } else {
                    buf.write(b);
                    if (prev == 0xFF && b == 0xD9) {
                        // End of JPEG
                        byte[] jpeg = buf.toByteArray();
                        conn.disconnect();
                        return jpeg;
                    }
                }
                prev = b;
            }
            conn.disconnect();
        } catch (Exception e) {
            Log.e(TAG, "Frame grab error", e);
        }
        return null;
    }

    private String callGemini(String apiKey, byte[] jpeg) throws IOException {
        String base64Image = Base64.encodeToString(jpeg, Base64.NO_WRAP);

        String prompt = "You are EcoLens, a waste disposal assistant. The user is wearing smart glasses and showing you items to dispose of.\n\n" +
                "Identify the foreground items (ignore background). For each item, classify how to dispose of it using: RECYCLABLE, COMPOSTABLE, GENERAL WASTE, E-WASTE, or HAZARDOUS.\n\n" +
                "Use this exact format:\n" +
                "ITEM: [item name] — [category]\n" +
                "- [part if separable]: [category]\n" +
                "TIP: [one sentence]\n\n" +
                "Only say NO WASTE DETECTED if there is nothing in the foreground.";

        JSONObject requestBody = new JSONObject();
        try {
            JSONArray contents = new JSONArray();
            JSONObject content = new JSONObject();
            JSONArray parts = new JSONArray();

            JSONObject textPart = new JSONObject();
            textPart.put("text", prompt);
            parts.put(textPart);

            JSONObject imagePart = new JSONObject();
            JSONObject inlineData = new JSONObject();
            inlineData.put("mime_type", "image/jpeg");
            inlineData.put("data", base64Image);
            imagePart.put("inline_data", inlineData);
            parts.put(imagePart);

            content.put("parts", parts);
            contents.put(content);
            requestBody.put("contents", contents);
        } catch (Exception e) {
            throw new IOException("JSON build error: " + e.getMessage());
        }

        Request request = new Request.Builder()
                .url(GEMINI_URL + apiKey)
                .post(RequestBody.create(
                        requestBody.toString(),
                        MediaType.parse("application/json")))
                .build();

        try (Response response = httpClient.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                String body = response.body() != null ? response.body().string() : "no body";
                throw new IOException("Gemini API error " + response.code() + ": " + body);
            }
            return response.body().string();
        }
    }

    private void parseAndShow(String geminiJson) {
        try {
            JSONObject json = new JSONObject(geminiJson);
            String text = json.getJSONArray("candidates")
                    .getJSONObject(0)
                    .getJSONObject("content")
                    .getJSONArray("parts")
                    .getJSONObject(0)
                    .getString("text");

            if (text.contains("NO WASTE DETECTED")) {
                showResult("👁  No Waste Detected", "Nothing to dispose of here.", true);
                return;
            }

            // Determine dominant category — scan only ITEM lines, not the full text
            boolean hasEwaste    = false;
            boolean hasHazardous = false;
            boolean hasRecyclable= false;
            boolean hasCompost   = false;
            boolean hasGeneral   = false;
            for (String line : text.split("\n")) {
                String t = line.trim().toUpperCase();
                if (!t.startsWith("ITEM:")) continue;
                if (t.contains("E-WASTE"))      hasEwaste     = true;
                if (t.contains("HAZARDOUS"))    hasHazardous  = true;
                if (t.contains("RECYCLABLE"))   hasRecyclable = true;
                if (t.contains("COMPOSTABLE"))  hasCompost    = true;
                if (t.contains("GENERAL WASTE"))hasGeneral    = true;
            }
            int typeCount = (hasRecyclable?1:0)+(hasCompost?1:0)+(hasGeneral?1:0)+(hasEwaste?1:0)+(hasHazardous?1:0);

            String categoryLabel;
            int bgColor;
            String categoryKey;
            if (hasEwaste && typeCount == 1) {
                categoryKey = "E-WASTE";    categoryLabel = "⚡  E-WASTE";      bgColor = 0xFF6A1B9A;
            } else if (hasHazardous && typeCount == 1) {
                categoryKey = "HAZARDOUS";  categoryLabel = "☣️  HAZARDOUS";    bgColor = 0xFF880E4F;
            } else if (hasRecyclable && typeCount == 1) {
                categoryKey = "RECYCLABLE"; categoryLabel = "♻️  RECYCLABLE";   bgColor = 0xFF1565C0;
            } else if (hasCompost && typeCount == 1) {
                categoryKey = "COMPOSTABLE";categoryLabel = "🌱  COMPOSTABLE";  bgColor = 0xFF2E7D32;
            } else if (hasGeneral && typeCount == 1) {
                categoryKey = "GENERAL";    categoryLabel = "🗑  GENERAL WASTE"; bgColor = 0xFFC62828;
            } else if (typeCount == 0) {
                categoryKey = "GENERAL";    categoryLabel = "🗑  GENERAL WASTE"; bgColor = 0xFFC62828;
            } else {
                categoryKey = "MIXED";      categoryLabel = "🔀  MIXED";         bgColor = 0xFFE65100;
            }

            String itemLine = extractItem(text);
            String tip = extractInstructions(text);
            final String glassesPayload = categoryKey + "|" + itemLine + "|" + tip;

            // Build display: clean up raw Gemini text line by line
            StringBuilder display = new StringBuilder();
            for (String line : text.split("\n")) {
                String t = line.trim();
                if (t.isEmpty()) continue;
                if (t.startsWith("ITEM:")) {
                    if (display.length() > 0) display.append("\n");
                    display.append("▸ ").append(t.substring(5).trim()).append("\n");
                } else if (t.startsWith("TIP:")) {
                    display.append("\n💡 ").append(t.substring(4).trim()).append("\n");
                } else if (t.startsWith("CATEGORY:")) {
                    // skip — shown in banner
                } else {
                    display.append(t).append("\n");
                }
            }
            final String finalLabel = categoryLabel;
            final int finalBg = bgColor;
            final String finalDisplay = display.toString().trim();

            mainHandler.post(() -> {
                tvCategory.setText(finalLabel);
                tvCategory.setBackgroundColor(finalBg);
                tvCategory.setTextColor(0xFFFFFFFF);
                tvInstructions.setText(finalDisplay);

                // Animate result card in
                resultCard.setVisibility(View.VISIBLE);
                resultCard.setAlpha(0f);
                resultCard.setTranslationY(40f);
                resultCard.animate().alpha(1f).translationY(0f).setDuration(350).start();
            });

            sendToGlasses(glassesPayload);

        } catch (Exception e) {
            showResult("Parse error: " + e.getMessage(), "", false);
        }
    }

    private String extractComponents(String text) {
        StringBuilder sb = new StringBuilder();
        for (String line : text.split("\n")) {
            String t = line.trim();
            if (t.startsWith("-") && (t.contains("RECYCLABLE") || t.contains("COMPOSTABLE") || t.contains("GENERAL WASTE"))) {
                sb.append(t).append("\n");
            }
        }
        return sb.toString().trim();
    }

    private String extractItem(String text) {
        int idx = text.indexOf("ITEM:");
        if (idx >= 0) {
            String sub = text.substring(idx + 5).trim();
            int end = sub.indexOf('\n');
            return end > 0 ? sub.substring(0, end).trim() : sub.trim();
        }
        return "Item";
    }

    private String extractInstructions(String text) {
        int idx = text.indexOf("TIP:");
        if (idx >= 0) {
            String sub = text.substring(idx + 4).trim();
            int end = sub.indexOf('\n');
            return end > 0 ? sub.substring(0, end).trim() : sub.trim();
        }
        return "";
    }

    private void showResult(String category, String detail, boolean success) {
        mainHandler.post(() -> {
            tvCategory.setText(category);
            tvInstructions.setText(detail);
            if (!success) tvCategory.setTextColor(0xFFEF5350);
        });
    }

    private void sendToGlasses(String message) {
        // Send result text to glasses display server on port 8081
        executor.execute(() -> {
            try {
                URL url = new URL("http://192.168.4.88:8081/result");
                HttpURLConnection conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setConnectTimeout(2000);
                byte[] body = message.getBytes("UTF-8");
                conn.getOutputStream().write(body);
                conn.getResponseCode();
                conn.disconnect();
            } catch (Exception ignored) {
                // Glasses display server is optional — silently fail
            }
        });
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        executor.shutdownNow();
    }
}
