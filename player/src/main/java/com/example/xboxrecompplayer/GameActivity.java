package com.example.xboxrecompplayer;

import android.app.Activity;
import android.content.Intent;
import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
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
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import androidx.core.content.FileProvider;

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
 *
 * Status na tela (7d-6): o TextView de status tem cor de texto
 * explicita (branco sobre preto) e quebra o nativeStatus() em linhas,
 * com "Jogo:" e "Pasta:" no cabecalho; atualiza a cada 1 s, antes e
 * durante o jogo. Sem a cor explicita, o tema claro deixava o texto
 * invisivel sobre o fundo escuro — foi por isso que o teste da run #6
 * nao mostrou nada ao apertar INICIAR JOGO.
 *
 * Partilha de logs por ZIP (7d-7): no teste da run #8 o app crashou ao
 * tocar INICIAR JOGO — comportamento novo (antes, o status travava em
 * runtime_stage=-1) e sem rastro na tela. O diagnostico depende do
 * player-runtime.log, que fica em filesDir e nao sai do aparelho sem
 * adb. O botao COMPARTILHAR LOGS (sempre visivel) cria um ZIP em
 * cacheDir com o log + game.json + info.txt e partilha via
 * FileProvider. Depois de um crash, o usuario reabre o app e partilha
 * o log do crash.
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
    private TextView folderStatus;
    private Button startButton;
    private Button chooseFolderButton;
    private Button shareLogsButton;
    private boolean gameFolderReady = false;
    private static final int REQUEST_GAME_FOLDER = 4201;
    private static final String PREFS_GAME_FOLDER = "game_folder";
    private static final String PREF_TREE_URI = "tree_uri";
    private final ExecutorService folderExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService logExecutor = Executors.newSingleThreadExecutor();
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
                if (s == null || s.isEmpty()) {
                    s = "Status indisponivel (nativeStatus vazio).";
                } else {
                    // O nativeStatus() vem numa linha so; quebra nos
                    // separadores para caber na tela e ser legivel.
                    s = s.replace("; ", ";\n").replace(". XBE ", ".\nXBE ");
                }
                String header = gameSlug != null ? "Jogo: " + gameSlug + "\n" : "";
                String folder = "Pasta: "
                        + (gameFolderReady ? "importada, pronta para iniciar"
                                : "nao importada") + "\n";
                status.setText(header + folder + s);
            } catch (Throwable ignored) {
                status.setText("Status indisponivel (erro ao ler nativeStatus).");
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
        // 7d-6: cor de texto EXPLICITA (branco sobre preto) + texto
        // alinhado a esquerda. Sem setTextColor, o tema claro do
        // aparelho deixava o texto escuro sobre o fundo escuro —
        // invisivel: no teste da run #6 o status nao aparecia mesmo
        // com o polling de 1 s funcionando (a mensagem da pasta, com
        // branco explicito, aparecia normalmente na mesma tela).
        status.setTextSize(13f);
        status.setTextColor(0xFFFFFFFF);
        status.setGravity(Gravity.START | Gravity.TOP);
        status.setPadding(24, 16, 24, 16);
        status.setBackgroundColor(0xCC000000);
        root.addView(status, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP));

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.VERTICAL);
        actions.setPadding(8, 4, 8, 8);
        folderStatus = new TextView(this);
        folderStatus.setText("Nenhuma pasta de jogo selecionada.");
        folderStatus.setTextColor(0xFFFFFFFF);
        folderStatus.setPadding(12, 8, 12, 8);
        actions.addView(folderStatus);

        chooseFolderButton = new Button(this);
        chooseFolderButton.setText("SELECIONAR PASTA DO JOGO");
        chooseFolderButton.setOnClickListener(v -> {
            Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            picker.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            startActivityForResult(picker, REQUEST_GAME_FOLDER);
        });
        actions.addView(chooseFolderButton);

        startButton = new Button(this);
        startButton.setText("INICIAR JOGO");
        startButton.setEnabled(false);
        startButton.setOnClickListener(v -> {
            if (!gameFolderReady) return;
            nativeRequestGameStart();
            startBackgroundService();
            Toast.makeText(this, "Inicializacao do jogo solicitada.",
                    Toast.LENGTH_SHORT).show();
        });
        actions.addView(startButton);

        // 7d-7: partilha de logs por ZIP — sempre visivel e sempre
        // habilitado, mesmo antes de iniciar o jogo: o crash acontece
        // no INICIAR JOGO, entao o botao precisa estar acessivel ao
        // reabrir o app depois do crash.
        shareLogsButton = new Button(this);
        shareLogsButton.setText("COMPARTILHAR LOGS");
        shareLogsButton.setOnClickListener(v -> shareLogs());
        actions.addView(shareLogsButton);
        root.addView(actions, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));

        setContentView(root);
        status.post(refreshStatus);
        String savedTree = getSharedPreferences(PREFS_GAME_FOLDER, MODE_PRIVATE)
                .getString(PREF_TREE_URI, null);
        if (savedTree != null) {
            folderStatus.setText("Pasta salva encontrada. Preparando arquivos...");
            importGameFolder(Uri.parse(savedTree));
        }
    }


    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_GAME_FOLDER || resultCode != RESULT_OK
                || data == null || data.getData() == null) return;
        Uri treeUri = data.getData();
        int flags = data.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        try {
            getContentResolver().takePersistableUriPermission(treeUri, flags);
            getSharedPreferences(PREFS_GAME_FOLDER, MODE_PRIVATE).edit()
                    .putString(PREF_TREE_URI, treeUri.toString()).apply();
            importGameFolder(treeUri);
        } catch (Exception e) {
            startButton.setEnabled(false);
            folderStatus.setText("Nao foi possivel acessar a pasta: " + e.getMessage());
        }
    }

    // O SAF fornece URIs; o runtime nativo precisa de um caminho POSIX.
    // Importamos a arvore escolhida para filesDir/game e preservamos subpastas.
    private void importGameFolder(Uri treeUri) {
        gameFolderReady = false;
        startButton.setEnabled(false);
        chooseFolderButton.setEnabled(false);
        folderStatus.setText("Importando arquivos da pasta selecionada...");
        folderExecutor.execute(() -> {
            File staging = new File(getFilesDir(), "game-import");
            File destination = new File(getFilesDir(), "game");
            try {
                deleteRecursively(staging);
                if (!staging.mkdirs() && !staging.isDirectory())
                    throw new IOException("nao foi possivel criar pasta temporaria");
                copyDocumentTree(treeUri, staging);
                deleteRecursively(destination);
                if (!staging.renameTo(destination))
                    throw new IOException("nao foi possivel finalizar a importacao");
                nativeSetGameDirectory(destination.getAbsolutePath());
                runOnUiThread(() -> {
                    gameFolderReady = true;
                    startButton.setEnabled(true);
                    chooseFolderButton.setEnabled(true);
                    folderStatus.setText("Pasta importada. Arquivos disponiveis para o jogo.");
                    Toast.makeText(this, "Pasta do jogo importada com sucesso.",
                            Toast.LENGTH_SHORT).show();
                });
            } catch (Exception e) {
                deleteRecursively(staging);
                runOnUiThread(() -> {
                    gameFolderReady = false;
                    startButton.setEnabled(false);
                    chooseFolderButton.setEnabled(true);
                    folderStatus.setText("Falha ao importar a pasta: " + e.getMessage());
                });
            }
        });
    }

    private void copyDocumentTree(Uri treeUri, File target) throws IOException {
        ContentResolver resolver = getContentResolver();
        Uri root = DocumentsContract.buildDocumentUriUsingTree(
                treeUri, DocumentsContract.getTreeDocumentId(treeUri));
        copyDocumentChildren(resolver, treeUri, root, target);
    }

    private void copyDocumentChildren(ContentResolver resolver, Uri treeUri,
            Uri parent, File target) throws IOException {
        Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
                treeUri, DocumentsContract.getDocumentId(parent));
        String[] columns = { DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE };
        try (Cursor cursor = resolver.query(childrenUri, columns, null, null, null)) {
            if (cursor == null) throw new IOException("nao foi possivel listar a pasta");
            while (cursor.moveToNext()) {
                String id = cursor.getString(0);
                String name = cursor.getString(1);
                String mime = cursor.getString(2);
                if (name == null || name.isEmpty() || name.equals(".") || name.equals("..")
                        || name.contains("/") || name.contains("\\\\")) continue;
                File output = new File(target, name);
                Uri document = DocumentsContract.buildDocumentUriUsingTree(treeUri, id);
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    if (!output.mkdirs() && !output.isDirectory())
                        throw new IOException("nao foi possivel criar subpasta " + name);
                    copyDocumentChildren(resolver, treeUri, document, output);
                } else {
                    try (InputStream input = resolver.openInputStream(document);
                            FileOutputStream stream = new FileOutputStream(output)) {
                        if (input == null) throw new IOException("arquivo inacessivel: " + name);
                        byte[] buffer = new byte[65536];
                        int count;
                        while ((count = input.read(buffer)) != -1) stream.write(buffer, 0, count);
                    }
                }
            }
        }
    }

    private static void deleteRecursively(File file) {
        if (file == null || !file.exists()) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) for (File child : children) deleteRecursively(child);
        }
        file.delete();
    }

    /** Partilha de logs por ZIP (7d-7). ZIP em cacheDir com
     * player-runtime.log + game.json (se existir) + info.txt, partilhado
     * via FileProvider. Roda em background; qualquer falha vira mensagem
     * na tela — partilhar log nunca pode crashar o app. Sem log, mostra
     * "Nenhum log encontrado" em vez de partilhar um ZIP vazio. */
    private void shareLogs() {
        folderStatus.setText("A preparar logs para partilhar...");
        logExecutor.execute(() -> {
            try {
                File log = new File(getFilesDir(), "player-runtime.log");
                if (!log.exists()) {
                    runOnUiThread(() -> folderStatus.setText(
                            "Nenhum log encontrado (player-runtime.log ausente)."));
                    return;
                }
                String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
                        .format(new Date());
                String base = "xboxrecomp-logs-"
                        + (gameSlug != null ? gameSlug : "sem-jogo") + "-" + stamp;
                File zip = new File(getCacheDir(), base + ".zip");
                // Limpa ZIPs antigos para nao acumular em cacheDir.
                File[] old = getCacheDir().listFiles();
                if (old != null) {
                    for (File f : old) {
                        if (f.getName().startsWith("xboxrecomp-logs-")
                                && !f.equals(zip)) f.delete();
                    }
                }
                try (ZipOutputStream out = new ZipOutputStream(
                        new FileOutputStream(zip))) {
                    addFileToZip(out, log, "player-runtime.log");
                    byte[] gameJson = readAssetBytes("game.json");
                    if (gameJson != null) {
                        out.putNextEntry(new ZipEntry("game.json"));
                        out.write(gameJson);
                        out.closeEntry();
                    }
                    byte[] info = buildInfoText().getBytes("UTF-8");
                    out.putNextEntry(new ZipEntry("info.txt"));
                    out.write(info);
                    out.closeEntry();
                }
                Uri uri = FileProvider.getUriForFile(this,
                        getPackageName() + ".fileprovider", zip);
                Intent share = new Intent(Intent.ACTION_SEND);
                share.setType("application/zip");
                share.putExtra(Intent.EXTRA_STREAM, uri);
                share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                runOnUiThread(() -> {
                    folderStatus.setText("Logs prontos para partilhar.");
                    startActivity(Intent.createChooser(share,
                            "Partilhar logs do XboxRecomp"));
                });
            } catch (Throwable t) {
                runOnUiThread(() -> folderStatus.setText(
                        "Falha ao preparar logs: " + t.getMessage()));
            }
        });
    }

    private static void addFileToZip(ZipOutputStream out, File file, String name)
            throws IOException {
        out.putNextEntry(new ZipEntry(name));
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] buffer = new byte[65536];
            int count;
            while ((count = in.read(buffer)) != -1) out.write(buffer, 0, count);
        }
        out.closeEntry();
    }

    private byte[] readAssetBytes(String name) {
        try (InputStream in = getAssets().open(name)) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[1024];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            return out.toByteArray();
        } catch (Exception ignored) {
            return null;
        }
    }

    private String buildInfoText() {
        String version = "desconhecida";
        try {
            version = getPackageManager()
                    .getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception ignored) {
        }
        return "slug: " + (gameSlug != null ? gameSlug : "sem jogo") + "\n"
                + "applicationId: " + getPackageName() + "\n"
                + "versao: " + version + "\n"
                + "aparelho: " + android.os.Build.MODEL
                + " (Android " + android.os.Build.VERSION.RELEASE + ")\n"
                + "data: " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                        .format(new Date()) + "\n";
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
        folderExecutor.shutdown();
        logExecutor.shutdown();
        super.onDestroy();
    }
}
