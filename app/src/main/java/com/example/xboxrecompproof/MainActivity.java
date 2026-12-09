package com.example.xboxrecompproof;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import com.chaquo.python.Python;
import com.chaquo.python.android.AndroidPlatform;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

public class MainActivity extends Activity {
    private static final String TAG = "XboxRecompProof";

    private TextView tv;
    private ProgressBar progress;
    private Button retry;
    private volatile boolean done = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.WHITE);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad, pad, pad);

        progress = new ProgressBar(this);
        root.addView(progress);

        tv = new TextView(this);
        tv.setTextColor(Color.BLACK);
        tv.setTextSize(18);
        tv.setPadding(0, pad, 0, pad);
        tv.setText("A executar prova Python...\n(primeira vez pode demorar: o Python e extraido na primeira abertura)");
        ScrollView scroll = new ScrollView(this);
        LinearLayout.LayoutParams scrollParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        scroll.addView(tv);
        root.addView(scroll, scrollParams);

        retry = new Button(this);
        retry.setText("Executar novamente");
        retry.setVisibility(View.GONE);
        retry.setOnClickListener(v -> runProof());
        root.addView(retry);

        setContentView(root);
        runProof();
    }

    private void runProof() {
        done = false;
        retry.setVisibility(View.GONE);
        progress.setVisibility(View.VISIBLE);
        tv.setText("A executar prova Python...\n(primeira vez pode demorar: o Python e extraido na primeira abertura)");
        // Vigia: se apos 45 s nada voltou, o arranque do Python esta
        // bloqueado (nao e so lentidao — o usuario ja aguardou 60+ s com a
        // tela em branco). Mostra isso na tela e libera o botao de retry,
        // para o bloqueio ficar visivel sem precisar de ADB/logcat.
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
            if (!done) {
                tv.append("\n\nAinda a executar apos 45 s — o arranque do Python parece bloqueado neste aparelho.");
                retry.setVisibility(View.VISIBLE);
            }
        }, 45000);
        new Thread(() -> {
            String result;
            try {
                if (!Python.isStarted()) {
                    Python.start(new AndroidPlatform(this));
                }
                Python py = Python.getInstance();
                result = py.getModule("proof").callAttr("check").toString();
            } catch (Throwable e) {
                // Throwable (nao so Exception): erros de carga nativa
                // (ex.: UnsatisfiedLinkError do libcapstone.so) sao Error,
                // e o catch (Exception) antigo deixava a thread morrer em
                // silencio sem nada aparecer na tela.
                result = "ERRO: " + e.toString();
                Log.e(TAG, "proof falhou", e);
            }
            writeLogFile(result);
            String r = result;
            runOnUiThread(() -> {
                done = true;
                progress.setVisibility(View.GONE);
                tv.setText(r);
                retry.setVisibility(View.VISIBLE);
            });
        }).start();
    }

    private void writeLogFile(String result) {
        try {
            File f = new File(getFilesDir(), "proof-result.txt");
            String stamp = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                    .format(new Date());
            FileWriter w = new FileWriter(f, false);
            w.write(stamp + "\n" + result + "\n");
            w.close();
            Log.i(TAG, "resultado gravado em " + f.getAbsolutePath());
        } catch (IOException e) {
            Log.e(TAG, "nao consegui gravar proof-result.txt", e);
        }
    }
}
