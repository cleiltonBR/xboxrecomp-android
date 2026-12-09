package com.example.xboxrecompplayer;

import android.app.Activity;
import android.content.Intent;
import android.hardware.input.InputManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;

/**
 * Jogador generico XboxRecomp (passo 7a + entrada 7b).
 *
 * Uma SurfaceView entrega a surface EGL ao JNI; um botao pede o start
 * do jogo; um TextView mostra o status do runtime (polling de
 * nativeStatus()). Nada aqui conhece o jogo: sem Title ID, sem paths
 * de jogo, sem controles especificos.
 *
 * Entrada (7b, portada do MOH): o overlay de toque (TouchControls) e
 * o gamepad fisico (GamepadInput) escrevem cada um no seu PadState; a
 * Activity faz o merge (botoes OR, analogico max, stick mais
 * defletido) e envia o resultado por nativeSetPadState. Com um pad
 * fisico conectado o overlay some (e volta ao desconectar). O estado
 * vai para o runtime pelo provedor player_pad_* do ramo ANDROID de
 * xinput_device.c, via dlsym em libgame.so.
 *
 * O diretorio do jogo e filesDir/game (com default.xbe dentro) -- o
 * mesmo contrato do port MOH. A libgame.so chega no APK em
 * jniLibs/arm64-v8a (copiada pelo workflow de empacotamento, 7d-2) e o
 * slug do jogo em assets/game.json (lido aqui e mostrado no status).
 * Sem jogo, o jogador mostra o status e a tela de espera EGL.
 *
 * Servico em primeiro plano (7d-3, modelo do MOH): GameService com
 * partial wake lock + notificacao persistente com acao "Parar jogo";
 * inicia no INICIAR JOGO e para na saida. Se nao puder iniciar, o
 * jogador continua so em foreground (fallback registrado no log).
 * Audio end-to-end (7c) existe: o JNI desliga a APU no shutdown, e o
 * status mostra o estado do AAudio (ativo, frames tocados, underruns).
 *
 * Diagnosticos (7d-1, patch v2): longjmp guard e CS Leave guard no
 * runtime, emulacao do read -1 no JNI, heartbeat a cada 2 s e maps
 * summary no boot, utilitario GOT-hook sem chamadores.
 *
 * Empacotamento (7d-2): o workflow copia a libgame.so do slug para
 * jniLibs/arm64-v8a e escreve assets/game.json (slug, applicationId,
 * build); o jogador le o slug dai e o mostra no status. O carregamento
 * em si nao precisa do slug: o JNI faz dlopen("libgame.so").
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
    private native void nativeSetPadState(int buttons, int a, int b, int x, int y,
            int black, int white, int lt, int rt,
            int lx, int ly, int rx, int ry);

    private TextView status;
    private String gameSlug; // slug do jogo em assets/game.json (7d-2); null no build local
    private TouchControls touchControls;
    private final PadState touchState = new PadState();
    private final PadState padState = new PadState();
    private boolean physicalPadConnected = false;
    private InputManager inputManager;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private final InputManager.InputDeviceListener deviceListener =
            new InputManager.InputDeviceListener() {
                @Override
                public void onInputDeviceAdded(int id) {
                    updateTouchVisibility();
                }

                @Override
                public void onInputDeviceRemoved(int id) {
                    updateTouchVisibility();
                }

                @Override
                public void onInputDeviceChanged(int id) {
                    updateTouchVisibility();
                }
            };

    private final Runnable refreshStatus = new Runnable() {
        @Override
        public void run() {
            try {
                String s = nativeStatus();
                status.setText(gameSlug != null ? "Jogo: " + gameSlug + "\n" + s : s);
            } catch (Exception ignored) {
            }
            status.postDelayed(this, 1000);
        }
    };

    /** Le o slug do jogo de assets/game.json (escrito pelo workflow de
     * empacotamento, 7d-2). Null no build local sem empacotamento: sem
     * game.json, sem slug — o jogador continua funcionando. */
    private String readGameSlug() {
        try (java.io.InputStream in = getAssets().open("game.json")) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[1024];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            org.json.JSONObject json = new org.json.JSONObject(out.toString("UTF-8"));
            String slug = json.optString("slug", null);
            return (slug == null || slug.isEmpty()) ? null : slug;
        } catch (Exception ignored) {
            return null;
        }
    }

    /** Merge toque + gamepad e envia o resultado ao runtime. */
    private void forwardMergedPad() {
        PadState merged = new PadState();
        merged.mergeFrom(touchState);
        merged.mergeFrom(padState);
        nativeSetPadState(
                merged.buttons,
                merged.analog[PadAnalog.A], merged.analog[PadAnalog.B],
                merged.analog[PadAnalog.X], merged.analog[PadAnalog.Y],
                merged.analog[PadAnalog.BLACK], merged.analog[PadAnalog.WHITE],
                merged.analog[PadAnalog.LT], merged.analog[PadAnalog.RT],
                merged.lx, merged.ly, merged.rx, merged.ry);
    }

    private void updateTouchVisibility() {
        physicalPadConnected = GamepadInput.isGamepadConnected();
        if (physicalPadConnected) {
            touchControls.releaseAll();
            touchState.clear();
        }
        touchControls.setVisibility(
                physicalPadConnected ? View.GONE : View.VISIBLE);
        forwardMergedPad();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        System.loadLibrary("player");
        gameSlug = readGameSlug();
        nativeConfigureLogging(getFilesDir().getAbsolutePath());
        nativeSetGameDirectory(new File(getFilesDir(), "game").getAbsolutePath());

        // Parada pedida pela acao "Parar jogo" da notificacao, com a
        // Activity destruida: desligar o jogo sem montar a UI nem o
        // renderer. (Com a Activity viva em background o mesmo pedido
        // chega via onNewIntent.) nativeStop sem start e seguro.
        if (GameService.ACTION_STOP_GAME.equals(
                getIntent() != null ? getIntent().getAction() : null)) {
            GameService.appendServiceLog(this,
                    "Background: stop requested from notification; stopping game");
            nativeStop();
            stopBackgroundService();
            finish();
            return;
        }

        FrameLayout root = new FrameLayout(this);
        SurfaceView rendererSurface = new SurfaceView(this);
        rendererSurface.getHolder().addCallback(this);
        root.addView(rendererSurface, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        // Overlay de toque acima da surface, abaixo da barra de status
        // e do botao INICIAR JOGO (adicionados depois, ficam por cima
        // e continuam recebendo o toque na area deles).
        touchControls = new TouchControls(this);
        touchControls.setListener(new TouchControls.Listener() {
            @Override
            public void onPadState(PadState state) {
                if (physicalPadConnected) return; // o pad fisico manda na entrada
                touchState.buttons = state.buttons;
                touchState.analog = state.analog.clone();
                touchState.lx = state.lx;
                touchState.ly = state.ly;
                touchState.rx = state.rx;
                touchState.ry = state.ry;
                forwardMergedPad();
            }
        });
        root.addView(touchControls, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        updateTouchVisibility();
        inputManager = (InputManager) getSystemService(INPUT_SERVICE);
        if (inputManager != null) {
            inputManager.registerInputDeviceListener(deviceListener, handler);
        }

        status = new TextView(this);
        status.setText(gameSlug != null
                ? "XboxRecomp Player\n\nJogo: " + gameSlug
                : "XboxRecomp Player\n\nNenhum jogo instalado.");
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
            startBackgroundService();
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
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent != null
                && GameService.ACTION_STOP_GAME.equals(intent.getAction())) {
            GameService.appendServiceLog(this,
                    "Background: stop requested from notification; stopping game");
            nativeStop();
            stopBackgroundService();
            finish();
        }
    }

    /** Inicia o GameService em primeiro plano quando o jogo comeca.
     * Falha aqui nao derruba o jogo: ele continua so em foreground
     * (mesmo fallback do MOH). O slug vai no Intent para o titulo da
     * notificacao; sem slug, o servico usa o rotulo padrao. */
    private void startBackgroundService() {
        try {
            Intent svc = new Intent(this, GameService.class);
            if (gameSlug != null) {
                svc.putExtra(GameService.EXTRA_GAME_SLUG, gameSlug);
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(svc);
            } else {
                startService(svc);
            }
            GameService.appendServiceLog(this,
                    "Background: game service start requested");
        } catch (Exception e) {
            GameService.appendServiceLog(this,
                    "Background: game service failed to start (" + e
                    + "); game continues in foreground only");
        }
    }

    private void stopBackgroundService() {
        try {
            stopService(new Intent(this, GameService.class));
        } catch (Exception ignored) {
        }
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (GamepadInput.handleKey(padState, event)) {
            forwardMergedPad();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (GamepadInput.handleKey(padState, event)) {
            forwardMergedPad();
            return true;
        }
        return super.onKeyUp(keyCode, event);
    }

    @Override
    public boolean onGenericMotionEvent(MotionEvent event) {
        if (GamepadInput.handleMotion(padState, event)) {
            forwardMergedPad();
            return true;
        }
        return super.onGenericMotionEvent(event);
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
        if (inputManager != null) {
            inputManager.unregisterInputDeviceListener(deviceListener);
        }
        nativeStop();
        stopBackgroundService();
        super.onDestroy();
    }
}
