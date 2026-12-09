package com.example.xboxrecompplayer;

import android.app.Activity;
import android.os.Bundle;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;

/**
 * Jogador generico XboxRecomp (passo 7a).
 *
 * Uma SurfaceView entrega a surface EGL ao JNI; um botao pede o start
 * do jogo; um TextView mostra o status do runtime (polling de
 * nativeStatus()). Nada aqui conhece o jogo: sem Title ID, sem paths
 * de jogo, sem controles especificos.
 *
 * O diretorio do jogo e filesDir/game (com default.xbe dentro) -- o
 * mesmo contrato do port MOH. Como os arquivos do jogo chegam la
 * (empacotados no APK ou importados) e decisao da 7d; nesta fase o
 * jogador sem jogo mostra o status e nao faz nada alem da tela de
 * espera EGL.
 *
 * Entrada de toque/gamepad (7b), servico em primeiro plano e audio
 * end-to-end (7c) ainda nao existem aqui.
 */
public class GameActivity extends Activity implements SurfaceHolder.Callback {

    private native String nativeStatus();
    private native void nativeStart(android.view.Surface surface);
    private native void nativeStop();
    private native void nativeSurfaceLost();
    private native void nativeShutdown();
    private native void nativeSetGameDirectory(String path);
    private native void nativeConfigureLogging(String directory);
    private native void nativeRequestGameStart();

    private TextView status;
    private final Runnable refreshStatus = new Runnable() {
        @Override
        public void run() {
            try {
                status.setText(nativeStatus());
            } catch (Exception ignored) {
            }
            status.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        System.loadLibrary("player");
        nativeConfigureLogging(getFilesDir().getAbsolutePath());
        nativeSetGameDirectory(new File(getFilesDir(), "game").getAbsolutePath());

        FrameLayout root = new FrameLayout(this);
        SurfaceView rendererSurface = new SurfaceView(this);
        rendererSurface.getHolder().addCallback(this);
        root.addView(rendererSurface, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        status = new TextView(this);
        status.setText("XboxRecomp Player\n\nNenhum jogo instalado.");
        status.setTextSize(14f);
        status.setGravity(Gravity.CENTER);
        status.setPadding(24, 16, 24, 16);
        status.setBackgroundColor(0x99000000);
        root.addView(status, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP));

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.VERTICAL);
        actions.setPadding(8, 4, 8, 8);
        Button startButton = new Button(this);
        startButton.setText("INICIAR JOGO");
        startButton.setOnClickListener(v -> {
            nativeRequestGameStart();
            Toast.makeText(this, "Inicializacao do jogo solicitada.",
                    Toast.LENGTH_SHORT).show();
        });
        actions.addView(startButton);
        root.addView(actions, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));

        setContentView(root);
        status.post(refreshStatus);
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        nativeStart(holder.getSurface());
    }

    // Rotacao ou volta do background: reattach, sem parar o jogo.
    // (No MOH, nativeStop + nativeStart aqui matava o jogo a cada
    // rotacao; o reattach preserva o jogo rodando.)
    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        nativeStart(holder.getSurface());
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        nativeSurfaceLost();
    }

    @Override
    protected void onDestroy() {
        nativeStop();
        super.onDestroy();
    }
}
