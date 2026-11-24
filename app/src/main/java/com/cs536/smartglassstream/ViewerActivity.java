package com.cs536.smartglassstream;

import android.content.SharedPreferences;
import android.os.Bundle;
import android.view.View;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import androidx.appcompat.app.AppCompatActivity;

public class ViewerActivity extends AppCompatActivity {

    private static final String PREFS = "ecolens";
    private static final String DEFAULT_SERVER = "192.168.137.1";

    private WebView webView;
    private EditText etServer;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_viewer);
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        webView  = findViewById(R.id.webView);
        etServer = findViewById(R.id.etServer);
        Button btnConnect = findViewById(R.id.btnConnect);

        // Can be set once via: adb shell am start -n .../.ViewerActivity --es server <laptop-ip>
        String fromIntent = getIntent().getStringExtra("server");
        boolean preset = fromIntent != null && !fromIntent.trim().isEmpty();
        etServer.setText(preset ? fromIntent.trim()
                : getSharedPreferences(PREFS, MODE_PRIVATE).getString("viewer_server", DEFAULT_SERVER));
        if (preset) findViewById(R.id.serverRow).setVisibility(View.GONE);

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        webView.setBackgroundColor(0xFF000000);
        webView.setWebViewClient(new WebViewClient());

        btnConnect.setOnClickListener(v -> connect());
        connect();
    }

    private void connect() {
        String ip = etServer.getText().toString().trim();
        if (ip.isEmpty()) return;
        SharedPreferences.Editor e = getSharedPreferences(PREFS, MODE_PRIVATE).edit();
        e.putString("viewer_server", ip).apply();
        webView.loadUrl("http://" + ip + ":5000/");
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        webView.destroy();
    }
}
