package com.example.xboxrecompproof;

import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;

import com.chaquo.python.Python;
import com.chaquo.python.android.AndroidPlatform;

public class MainActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        TextView tv = new TextView(this);
        tv.setText("A executar prova Python...");
        setContentView(tv);
        new Thread(() -> {
            String result;
            try {
                if (!Python.isStarted()) {
                    Python.start(new AndroidPlatform(this));
                }
                Python py = Python.getInstance();
                result = py.getModule("proof").callAttr("check").toString();
            } catch (Exception e) {
                result = "ERRO: " + e.toString();
            }
            String r = result;
            runOnUiThread(() -> tv.setText(r));
        }).start();
    }
}
