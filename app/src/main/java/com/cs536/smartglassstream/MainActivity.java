package com.cs536.smartglassstream;

import android.content.Intent;
import android.os.Bundle;
import android.widget.Button;
import androidx.appcompat.app.AppCompatActivity;

public class MainActivity extends AppCompatActivity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        Button btnStream = findViewById(R.id.btnStream);
        Button btnView = findViewById(R.id.btnView);

        Button btnEcoLens = findViewById(R.id.btnEcoLens);

        btnStream.setOnClickListener(v ->
                startActivity(new Intent(this, StreamerActivity.class)));

        btnView.setOnClickListener(v ->
                startActivity(new Intent(this, ViewerActivity.class)));

        btnEcoLens.setOnClickListener(v ->
                startActivity(new Intent(this, EcoLensActivity.class)));
    }
}
