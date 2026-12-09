package com.example.xboxrecompproof;

import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.activity.ComponentActivity;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.core.content.FileProvider;

import com.chaquo.python.Python;
import com.chaquo.python.android.AndroidPlatform;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * XboxRecomp para Android - ferramenta (passo 6).
 *
 * Fluxo todo por botao, sem comando manual e sem Termux:
 *   1. "Escolher XBE" (SAF) -> o XBE e copiado para um arquivo interno.
 *   2. "Recompilar" -> Python embutido roda xbe_parser -> disasm -> recomp
 *      (recomp_bridge.py) numa thread de fundo; o progresso vem de
 *      progress.json por polling e a tela mostra a etapa + tempo decorrido.
 *   3. Resumo na tela + "Salvar arquivos gerados" (SAF: grava os 3
 *      arquivos — recompiled.c, recomp_dispatch.c e recomp_functions.h —
 *      numa pasta escolhida), "Partilhar C gerado" (FileProvider) e
 *      "Enviar para empacotar" (GitHub Actions).
 *   4. "Executar prova" roda o proof.check() do passo 5 (mantido intacto).
 *
 * Layout: o texto do resultado vive num ScrollView (peso 1, fillViewport) e
 * os botoes ficam FORA dele, fixos embaixo - o texto nunca fica cortado
 * atras de botao e a rolagem funciona (correcao do relato de 2026-12-09:
 * texto cortado no topo sem conseguir deslizar).
 */
public class MainActivity extends ComponentActivity {
    private static final String TAG = "XboxRecomp";

    private ScrollView scroll;
    private TextView tv;
    private ProgressBar progress;
    private Button pickBtn;
    private Button recompileBtn;
    private Button saveBtn;
    private Button shareBtn;
    private Button packageBtn;
    private Button proofBtn;
    private Button settingsBtn;

    private ActivityResultLauncher<String> pickXbe;
    private ActivityResultLauncher<Uri> saveFolder;

    private File pickedXbe;
    private String pickedName;
    private File lastCFile;
    private String lastSlug;
    private String lastTitle;
    private volatile boolean working = false;
    private volatile boolean proofDone = false;
    private Handler handler;
    private Runnable progressPoll;
    private PowerManager.WakeLock wakeLock;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        handler = new Handler(Looper.getMainLooper());

        pickXbe = registerForActivityResult(
                new ActivityResultContracts.GetContent(), this::onXbePicked);
        saveFolder = registerForActivityResult(
                new ActivityResultContracts.OpenDocumentTree(),
                this::onSaveFolderPicked);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.WHITE);
        // Fix de layout do passo 5 (commit e67b9c5f, mantido aqui): no
        // Android 15+ (targetSdk 35) o edge-to-edge e forcado — sem
        // fitsSystemWindows o conteudo fica atras da barra de status e da
        // barra de navegacao (o "problema de redimensionamento" do print).
        root.setFitsSystemWindows(true);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad, pad, pad);

        TextView header = new TextView(this);
        header.setText("XboxRecomp - recompilar XBE");
        header.setTextColor(Color.BLACK);
        header.setTextSize(20);
        root.addView(header);

        progress = new ProgressBar(this);
        progress.setVisibility(View.GONE);
        root.addView(progress);

        tv = new TextView(this);
        tv.setTextColor(Color.BLACK);
        tv.setTextSize(18);
        tv.setPadding(0, pad, 0, pad);
        tv.setText("Escolha um XBE para recompilar.\n\n"
                + "O arquivo e copiado para dentro do app e o pipeline "
                + "xbe_parser -> disasm -> recomp roda no aparelho "
                + "(Python embutido). Jogos grandes podem levar minutos.");
        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        // Fix de layout do passo 5 (commit e67b9c5f, mantido aqui): nada
        // dentro do ScrollView pode roubar o foco e arrastar a rolagem
        // sozinho, e o TextView precisa de LayoutParams explicitos
        // (MATCH_PARENT x WRAP_CONTENT) como filho de ScrollView.
        scroll.setDescendantFocusability(
                ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        LinearLayout.LayoutParams scrollParams =
                new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        scroll.addView(tv, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT,
                ScrollView.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, scrollParams);

        pickBtn = button(root, "Escolher XBE", v -> pickXbe.launch("*/*"));
        recompileBtn = button(root, "Recompilar", v -> runRecompile());
        recompileBtn.setEnabled(false);
        saveBtn = button(root, "Salvar arquivos gerados",
                v -> saveGenerated());
        saveBtn.setEnabled(false);
        shareBtn = button(root, "Partilhar C gerado", v -> shareGenerated());
        shareBtn.setEnabled(false);
        packageBtn = button(root, "Enviar para empacotar (GitHub Actions)",
                v -> sendToPackage());
        packageBtn.setEnabled(false);
        proofBtn = button(root, "Executar prova", v -> runProof());
        settingsBtn = button(root, "Configurar GitHub",
                v -> showTokenDialog());

        setContentView(root);
        restorePreviousC();
    }

    // ---------- restaurar C gerado anterior ----------
    // lastCFile/lastSlug sao so campos em memoria: ao atualizar o app o
    // processo morre e os botoes voltavam desabilitados, obrigando a
    // recompilar (~6 min) mesmo com os arquivos intactos em
    // filesDir/recomp/<slug>/recomp/. Ao abrir, procura o diretorio de
    // jogo mais recente com recompiled.c e restaura, habilitando
    // Salvar/Partilhar/Enviar sem recompilar. O slug restaurado e o nome
    // do diretorio — o mesmo usado em games/<slug>/ no empacotamento.
    private void restorePreviousC() {
        try {
            File base = new File(getFilesDir(), "recomp");
            File[] dirs = base.listFiles();
            if (dirs == null) {
                return;
            }
            File best = null;
            File bestC = null;
            long bestTime = -1;
            for (File dir : dirs) {
                if (!dir.isDirectory()) {
                    continue;
                }
                File c = new File(new File(dir, "recomp"), "recompiled.c");
                if (!c.isFile()) {
                    c = new File(dir, "recompiled.c");
                }
                if (c.isFile() && c.lastModified() > bestTime) {
                    best = dir;
                    bestC = c;
                    bestTime = c.lastModified();
                }
            }
            if (bestC == null) {
                return;
            }
            lastCFile = bestC;
            lastSlug = best.getName();
            lastTitle = lastSlug;
            setWorking(false);
            setText("C gerado anterior encontrado: " + lastSlug + " ("
                    + lastCFile.length() / 1024 + " KB) - pronto para "
                    + "salvar, partilhar ou enviar para empacotar, sem "
                    + "recompilar.\n\nEscolha um XBE para recompilar outro "
                    + "jogo, ou toque em \"Enviar para empacotar (GitHub "
                    + "Actions)\" para empacotar este.");
        } catch (Exception e) {
            Log.w(TAG, "nao consegui restaurar o C anterior", e);
            // sem C anterior: comportamento atual inalterado, botoes
            // Salvar/Partilhar/Enviar continuam desabilitados
        }
    }

    private Button button(LinearLayout root, String text,
                          View.OnClickListener onClick) {
        Button b = new Button(this);
        b.setText(text);
        b.setOnClickListener(onClick);
        root.addView(b);
        return b;
    }

    // ---------- escolha do XBE (SAF) ----------

    private void onXbePicked(Uri uri) {
        if (uri == null) {
            return;
        }
        try {
            String name = displayName(uri);
            if (name == null || name.isEmpty()) {
                name = "default.xbe";
            }
            pickedName = name;
            File dir = new File(getFilesDir(), "xbe");
            dir.mkdirs();
            pickedXbe = new File(dir, sanitizeFileName(name));
            InputStream in = getContentResolver().openInputStream(uri);
            if (in == null) {
                throw new IOException(
                        "nao consegui abrir o arquivo escolhido");
            }
            copyStream(in, new FileOutputStream(pickedXbe));
            recompileBtn.setEnabled(true);
            saveBtn.setEnabled(false);
            shareBtn.setEnabled(false);
            packageBtn.setEnabled(false);
            lastCFile = null;
            setText("XBE escolhido: " + name
                    + " (" + pickedXbe.length() / 1024 + " KB).\n\n"
                    + "Toque em \"Recompilar\". Jogos grandes podem levar "
                    + "minutos - deixe o app aberto.");
        } catch (Exception e) {
            Log.e(TAG, "falha ao copiar o XBE", e);
            setText("ERRO ao ler o XBE escolhido: " + e);
        }
    }

    private String displayName(Uri uri) {
        try (Cursor c = getContentResolver().query(
                uri, new String[]{OpenableColumns.DISPLAY_NAME},
                null, null, null)) {
            if (c != null && c.moveToFirst()) {
                return c.getString(0);
            }
        } catch (Exception ignored) {
            // cai para o nome padrao
        }
        return null;
    }

    // ---------- recompilacao ----------

    private void runRecompile() {
        if (pickedXbe == null || working) {
            return;
        }
        working = true;
        setWorking(true);
        String slug = slugFrom(pickedName) + "-"
                + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
                        .format(new Date());
        File workDir = new File(new File(getFilesDir(), "recomp"), slug);
        workDir.mkdirs();
        acquireWakeLock();
        final long t0 = System.currentTimeMillis();
        progressPoll = new Runnable() {
            @Override
            public void run() {
                if (!working) {
                    return;
                }
                String stage = readProgress(workDir);
                long elapsed = (System.currentTimeMillis() - t0) / 1000;
                setText("A recompilar " + pickedName + " (" + elapsed + " s)"
                        + "\nEtapa: " + stage
                        + "\n\nJogos grandes podem levar minutos - "
                        + "deixe o app aberto.");
                handler.postDelayed(this, 500);
            }
        };
        handler.post(progressPoll);
        new Thread(() -> {
            String json;
            try {
                if (!Python.isStarted()) {
                    Python.start(new AndroidPlatform(this));
                }
                Python py = Python.getInstance();
                json = py.getModule("recomp_bridge")
                        .callAttr("recompile",
                                pickedXbe.getAbsolutePath(),
                                workDir.getAbsolutePath())
                        .toString();
            } catch (Throwable e) {
                Log.e(TAG, "recompile falhou", e);
                json = "{\"ok\":false,\"stage\":\"app\","
                        + "\"error\":\"" + escapeJson(e.toString()) + "\"}";
            }
            String result = json;
            File wd = workDir;
            runOnUiThread(() -> onRecompileFinished(result, wd, slug));
        }).start();
    }

    private void onRecompileFinished(String json, File workDir, String slug) {
        working = false;
        handler.removeCallbacks(progressPoll);
        releaseWakeLock();
        setWorking(false);
        try {
            JSONObject r = new JSONObject(json);
            if (!r.optBoolean("ok", false)) {
                String err = r.optString("error", "erro desconhecido");
                String tb = r.optString("traceback", "");
                setText("ERRO na etapa " + r.optString("stage", "?") + ":\n"
                        + err + (tb.isEmpty() ? "" : "\n\n" + tb)
                        + "\n\nTente outro XBE ou toque em Recompilar.");
                return;
            }
            lastCFile = new File(r.getString("c_file"));
            lastSlug = slug;
            lastTitle = r.optString("title", pickedName);
            saveBtn.setEnabled(true);
            shareBtn.setEnabled(true);
            packageBtn.setEnabled(true);
            setText("Recompilacao concluida em "
                    + r.optDouble("elapsed_s", 0) + " s.\n\n"
                    + "Jogo: " + lastTitle + "\n"
                    + "Title ID: " + r.optString("title_id", "?") + "\n"
                    + "Funcoes: " + r.optInt("translated", 0) + "/"
                    + r.optInt("functions_total", 0) + " traduzidas, "
                    + r.optInt("failed", 0) + " falhas\n"
                    + "Linhas de C: " + r.optInt("lines", 0) + "\n"
                    + "C gerado: " + lastCFile.getName() + " ("
                    + r.optLong("c_size", 0) / 1024 + " KB)\n"
                    + "SHA-256: " + r.optString("c_sha256", "?") + "\n\n"
                    + "Salve os 3 arquivos gerados (C + dispatch + "
                    + "header), partilhe o C, ou envie para "
                    + "empacotar o APK nas Actions.");
            writeLogFile("recompile " + slug + ":\n" + json);
        } catch (Exception e) {
            Log.e(TAG, "resultado invalido", e);
            setText("ERRO: resultado invalido da recompilacao: " + e
                    + "\n\nJSON: " + json);
        }
    }

    private String readProgress(File workDir) {
        try {
            File f = new File(workDir, "progress.json");
            if (!f.exists()) {
                return "a iniciar...";
            }
            byte[] data = new byte[(int) f.length()];
            int n = 0;
            try (FileInputStream in = new FileInputStream(f)) {
                n = in.read(data);
            }
            if (n <= 0) {
                return "a iniciar...";
            }
            JSONObject p = new JSONObject(
                    new String(data, 0, n, StandardCharsets.UTF_8));
            String stage = p.optString("stage", "?");
            String detail = p.optString("detail", "");
            return stage + (detail.isEmpty() ? "" : " - " + detail);
        } catch (Exception e) {
            return "a iniciar...";
        }
    }

    // ---------- salvar / partilhar ----------

    // Salva os 3 arquivos gerados (C + dispatch + header) numa pasta
    // escolhida pelo usuario. Antes so o recompiled.c era salvo e os
    // outros dois ficavam so no armazenamento interno do app — ao
    // desinstalar, perdiam-se e era preciso recompilar tudo de novo.
    private void saveGenerated() {
        if (lastCFile == null) {
            return;
        }
        saveFolder.launch(null);
    }

    private void onSaveFolderPicked(Uri treeUri) {
        if (treeUri == null || lastCFile == null) {
            return;
        }
        File dir = lastCFile.getParentFile();
        String[] names = new String[]{"recompiled.c",
                "recomp_dispatch.c", "recomp_functions.h",
                "recomp_stubs_unresolved.c"};
        StringBuilder saved = new StringBuilder();
        StringBuilder missing = new StringBuilder();
        for (String name : names) {
            File f = new File(dir, name);
            if (!f.isFile()) {
                if (missing.length() > 0) {
                    missing.append(", ");
                }
                missing.append(name);
                continue;
            }
            try {
                Uri docUri = DocumentsContract.createDocument(
                        getContentResolver(), treeUri, "text/plain", name);
                if (docUri == null) {
                    throw new IOException(
                            "nao consegui criar " + name + " na pasta");
                }
                OutputStream out =
                        getContentResolver().openOutputStream(docUri);
                if (out == null) {
                    throw new IOException(
                            "nao consegui abrir o destino de " + name);
                }
                copyStream(new FileInputStream(f), out);
                if (saved.length() > 0) {
                    saved.append(", ");
                }
                saved.append(name);
            } catch (Exception e) {
                Log.e(TAG, "falha ao salvar " + name, e);
                if (missing.length() > 0) {
                    missing.append(", ");
                }
                missing.append(name + " (erro: " + e.getMessage() + ")");
            }
        }
        String msg = "\n\nArquivos salvos: " + saved;
        if (missing.length() > 0) {
            msg += "\nNao salvos: " + missing;
        }
        setText(tv.getText() + msg);
    }

    private void shareGenerated() {
        if (lastCFile == null) {
            return;
        }
        try {
            Uri uri = FileProvider.getUriForFile(this,
                    "com.example.xboxrecompproof.fileprovider", lastCFile);
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("text/plain");
            send.putExtra(Intent.EXTRA_STREAM, uri);
            send.putExtra(Intent.EXTRA_SUBJECT,
                    lastSlug + "_recompiled.c");
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(send, "Partilhar C gerado"));
        } catch (Exception e) {
            Log.e(TAG, "falha ao partilhar", e);
            setText(tv.getText() + "\n\nERRO ao partilhar: " + e);
        }
    }

    // ---------- empacotar nas Actions ----------

    private void sendToPackage() {
        if (lastCFile == null || working) {
            return;
        }
        if (!GitHubPackaging.hasToken(this)) {
            setText(tv.getText() + "\n\nToken do GitHub nao configurado. "
                    + "Use \"Configurar GitHub\" e cole um token com "
                    + "contents:write + actions:write neste repositorio.");
            return;
        }
        working = true;
        setWorking(true);
        setText("A enviar o C gerado para o GitHub e disparar o "
                + "empacotamento...\n\nIsso nao recompila de novo - so sobe "
                + "o arquivo e pede o build nas Actions.");
        File cFile = lastCFile;
        String slug = lastSlug;
        new Thread(() -> {
            String msg;
            try {
                String url = GitHubPackaging.pushAndDispatch(
                        MainActivity.this, cFile, slug,
                        p -> runOnUiThread(() -> setText(
                                tv.getText() + "\n\n" + p)));
                msg = "Enviado para empacotar!\n\n"
                        + "O C gerado foi para games/" + slug
                        + "/recompiled.c e o workflow foi disparado.\n"
                        + "Acompanhe em:\n" + url;
            } catch (Throwable e) {
                // Throwable, nao Exception: OutOfMemoryError e um Error e
                // antes matava o app em vez de virar mensagem legivel.
                Log.e(TAG, "dispatch falhou", e);
                if (e instanceof OutOfMemoryError) {
                    msg = "ERRO ao enviar para empacotar: memoria "
                            + "insuficiente para enviar um arquivo tao "
                            + "grande por este caminho. O C gerado continua "
                            + "salvo no aparelho; tente de novo numa rede "
                            + "estavel ou partilhe o arquivo.";
                } else {
                    String detail = e.getMessage();
                    msg = "ERRO ao enviar para empacotar: "
                            + (detail != null ? detail : e.toString());
                }
            }
            String m = msg;
            runOnUiThread(() -> {
                working = false;
                setWorking(false);
                setText(tv.getText() + "\n\n" + m);
            });
        }).start();
    }

    private void showTokenDialog() {
        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        input.setHint("Token do GitHub (ghp_... ou fine-grained)");
        new AlertDialog.Builder(this)
                .setTitle("Token do GitHub")
                .setMessage(GitHubPackaging.hasToken(this)
                        ? "Token ja configurado. Cole um novo para trocar, "
                        + "ou apague."
                        : "Cole um token com contents:write + actions:write "
                        + "no repositorio xboxrecomp-android. Ele fica "
                        + "guardado com criptografia no aparelho.")
                .setView(input)
                .setPositiveButton("Salvar", (d, w) -> {
                    try {
                        GitHubPackaging.saveToken(
                                MainActivity.this,
                                input.getText().toString());
                        setText("Token guardado com criptografia.");
                    } catch (Exception e) {
                        setText("ERRO ao guardar o token: " + e);
                    }
                })
                .setNeutralButton("Apagar", (d, w) -> {
                    try {
                        GitHubPackaging.clearToken(MainActivity.this);
                        setText("Token apagado.");
                    } catch (Exception e) {
                        setText("ERRO ao apagar o token: " + e);
                    }
                })
                .setNegativeButton("Cancelar", null)
                .show();
    }

    // ---------- prova do passo 5 (mantida) ----------

    private void runProof() {
        if (working) {
            return;
        }
        working = true;
        proofDone = false;
        setWorking(true);
        setText("A executar prova Python...\n"
                + "(primeira vez pode demorar: o Python e extraido na "
                + "primeira abertura)");
        handler.postDelayed(() -> {
            if (!proofDone) {
                setText(tv.getText() + "\n\nAinda a executar apos 45 s - o "
                        + "arranque do Python parece bloqueado neste "
                        + "aparelho.");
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
                result = "ERRO: " + e.toString();
                Log.e(TAG, "proof falhou", e);
            }
            writeLogFile(result);
            String r = result;
            runOnUiThread(() -> {
                proofDone = true;
                working = false;
                setWorking(false);
                setText(r);
            });
        }).start();
    }

    // ---------- utilidades ----------

    private void setWorking(boolean w) {
        progress.setVisibility(w ? View.VISIBLE : View.GONE);
        pickBtn.setEnabled(!w);
        proofBtn.setEnabled(!w);
        settingsBtn.setEnabled(!w);
        recompileBtn.setEnabled(!w && pickedXbe != null);
        saveBtn.setEnabled(!w && lastCFile != null);
        shareBtn.setEnabled(!w && lastCFile != null);
        packageBtn.setEnabled(!w && lastCFile != null);
    }

    private void setText(String text) {
        tv.setText(text);
        // Fix de layout do passo 5 (commit e67b9c5f, mantido aqui): volta
        // a rolagem para o topo sempre que o texto muda, para nenhuma
        // rolagem antiga deixar as primeiras linhas escondidas.
        scroll.post(() -> scroll.scrollTo(0, 0));
    }

    private void acquireWakeLock() {
        try {
            PowerManager pm = (PowerManager)
                    getSystemService(Context.POWER_SERVICE);
            wakeLock = pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK, "XboxRecomp:recompile");
            wakeLock.acquire(30 * 60 * 1000L);
        } catch (Exception e) {
            Log.w(TAG, "wake lock indisponivel", e);
        }
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Exception ignored) {
            // ja liberado
        }
        wakeLock = null;
    }

    private void writeLogFile(String result) {
        try {
            File f = new File(getFilesDir(), "proof-result.txt");
            String stamp = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss",
                    Locale.US).format(new Date());
            FileWriter w = new FileWriter(f, false);
            w.write(stamp + "\n" + result + "\n");
            w.close();
        } catch (IOException e) {
            Log.e(TAG, "nao consegui gravar proof-result.txt", e);
        }
    }

    private static String sanitizeFileName(String name) {
        return name.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    private static String slugFrom(String name) {
        String base = name.replaceAll("(?i)\\.xbe$", "");
        String slug = base.toLowerCase(Locale.US)
                .replaceAll("[^a-z0-9]+", "-")
                .replaceAll("^-+|-+$", "");
        return slug.isEmpty() ? "jogo" : slug;
    }

    private static String escapeJson(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r");
    }

    private static void copyStream(InputStream in, OutputStream out)
            throws IOException {
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) >= 0) {
            out.write(buf, 0, n);
        }
        out.flush();
        in.close();
        out.close();
    }
}
