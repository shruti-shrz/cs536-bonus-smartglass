package com.cs536.smartglassstream;

import android.os.Bundle;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import androidx.appcompat.app.AppCompatActivity;

public class ViewerActivity extends AppCompatActivity {

    private WebView webView;
    private EditText etGlassesIp;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_viewer);
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        webView = findViewById(R.id.webView);
        etGlassesIp = findViewById(R.id.etGlassesIp);
        Button btnConnect = findViewById(R.id.btnConnect);

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(false);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        webView.setWebViewClient(new WebViewClient());

        btnConnect.setOnClickListener(v -> connect());
        connect();
    }

    private void connect() {
        String ip = etGlassesIp.getText().toString().trim();
        if (!ip.isEmpty()) {
            webView.loadUrl("http://" + ip + ":8080");
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        webView.destroy();
    }
}
