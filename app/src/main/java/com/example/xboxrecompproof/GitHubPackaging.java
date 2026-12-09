package com.example.xboxrecompproof;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;

import androidx.security.crypto.EncryptedSharedPreferences;
import androidx.security.crypto.MasterKey;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.GZIPOutputStream;

/**
 * Empacotamento via GitHub Actions (passo 6, alternativa B).
 *
 * O app recompila no aparelho; o APK do jogo e montado nas Actions. O fluxo,
 * todo por botao, sem comando manual:
 *
 *   1. O usuario cola UM token do GitHub (classico ou fine-grained, com
 *      contents:write + actions:write neste repositorio), guardado com
 *      criptografia (EncryptedSharedPreferences). O token nunca vai para
 *      log nem para tela.
 *   2. "Enviar para empacotar" sobe os 3 arquivos do C gerado para
 *      games/<slug>/ na branch main (recompiled.c.gz — o C compactado
 *      com gzip, porque o .c cru em base64 passa do limite da API —
 *      + recomp_dispatch.c + recomp_functions.h; API de conteudo, cria
 *      ou atualiza com o sha atual quando ja existe).
 *   3. Dispara o workflow android-package-game.yml via workflow_dispatch
 *      (POST .../dispatches, 204 esperado). O workflow descompacta o
 *      .gz antes do build e monta o jogo; o app mostra o link das
 *      Actions para acompanhar.
 *
 * Sem token configurado, ou se o workflow ainda nao existir no repo
 * (ele e criado via navegador pelo passo 6 - o App nao tem permissao
 * Workflows), o erro vem como mensagem legivel, nunca como crash.
 */
public class GitHubPackaging {
    private static final String OWNER = "cleiltonBR";
    private static final String REPO = "xboxrecomp-android";
    private static final String WORKFLOW = "android-package-game.yml";
    private static final String API = "https://api.github.com";

    private static final String PREFS = "github_prefs";
    private static final String KEY_TOKEN = "github_token";

    public static boolean hasToken(Context ctx) {
        return getToken(ctx) != null;
    }

    public static String getToken(Context ctx) {
        try {
            SharedPreferences prefs = encryptedPrefs(ctx);
            String t = prefs.getString(KEY_TOKEN, null);
            return (t != null && !t.trim().isEmpty()) ? t.trim() : null;
        } catch (Exception e) {
            return null;
        }
    }

    public static void saveToken(Context ctx, String token) throws Exception {
        encryptedPrefs(ctx).edit().putString(KEY_TOKEN, token.trim()).apply();
    }

    public static void clearToken(Context ctx) throws Exception {
        encryptedPrefs(ctx).edit().remove(KEY_TOKEN).apply();
    }

    private static SharedPreferences encryptedPrefs(Context ctx)
            throws Exception {
        MasterKey key = new MasterKey.Builder(ctx)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build();
        return EncryptedSharedPreferences.create(
                ctx, PREFS, key,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme
                        .AES256_GCM);
    }

    /** Chamado na thread de fundo para relatar o andamento do envio. */
    public interface ProgressListener {
        void onProgress(String msg);
    }

    /** Sobe o C gerado e dispara o workflow. Devolve a URL das Actions. */
    public static String pushAndDispatch(Context ctx, File cFile,
                                        String slug) throws Exception {
        return pushAndDispatch(ctx, cFile, slug, null);
    }

    public static String pushAndDispatch(Context ctx, File cFile,
                                        String slug,
                                        ProgressListener progress)
            throws Exception {
        String token = getToken(ctx);
        if (token == null) {
            throw new Exception("Token do GitHub nao configurado. "
                    + "Use \"Configurar GitHub\" primeiro.");
        }
        // O link precisa dos 4 arquivos: o C, a tabela de dispatch
        // (recomp_lookup), o header com as declaracoes e os stubs de
        // alvos nao resolvidos (recomp_stubs_unresolved.c, gerado pela
        // ponte quando o jogo tem saltos p/ o meio de funcoes - sem ele
        // o link falha com 281 erros de declaracao implicita no MOH).
        // Todos vivem no mesmo diretorio do C gerado.
        //
        // O C vai compactado com gzip: o .c cru do MOH tem ~71 MB, e o
        // base64 dele (~95 MB) e rejeitado pela Contents API com 422
        // "file is too large to be processed". C gerado e texto muito
        // repetitivo e comprime para poucos MB — o .gz em base64 cabe
        // no limite da API. O workflow descompacta antes do build.
        int total = 4;
        int done = 0;
        note(progress, "A compactar recompiled.c ("
                + (cFile.length() / 1024) + " KB) para enviar...");
        File gzFile = gzipFile(ctx, cFile);
        try {
            note(progress, "A enviar recompiled.c.gz ("
                    + (gzFile.length() / 1024) + " KB) para o GitHub...");
            putFile(ctx, token, "games/" + slug + "/recompiled.c.gz",
                    gzFile, slug);
        } finally {
            // O .gz e temporario (vive no cache do app); o .c original
            // continua salvo no aparelho.
            gzFile.delete();
        }
        note(progress, "recompiled.c.gz enviado (" + (++done) + "/" + total
                + ").");
        File dir = cFile.getParentFile();
        for (String extra : new String[]{"recomp_dispatch.c",
                "recomp_functions.h", "recomp_stubs_unresolved.c"}) {
            File f = new File(dir, extra);
            if (f.isFile()) {
                note(progress, "A enviar " + extra + " ("
                        + (f.length() / 1024) + " KB)...");
                putFile(ctx, token, "games/" + slug + "/" + extra, f, slug);
                note(progress, extra + " enviado (" + (++done) + "/" + total
                        + ").");
            }
        }

        JSONObject dispatch = new JSONObject();
        dispatch.put("ref", "main");
        JSONObject inputs = new JSONObject();
        inputs.put("game", slug);
        dispatch.put("inputs", inputs);
        api(ctx, token, "POST",
                "/repos/" + OWNER + "/" + REPO
                        + "/actions/workflows/" + WORKFLOW + "/dispatches",
                dispatch.toString(), 204);

        return "https://github.com/" + OWNER + "/" + REPO
                + "/actions/workflows/" + WORKFLOW;
    }

    private static void note(ProgressListener progress, String msg) {
        if (progress != null) {
            progress.onProgress(msg);
        }
    }

    /** Compacta um arquivo com gzip, por streaming (sem carregar o
     * arquivo na memoria — o mesmo padrao do upload: blocos de 64 KB).
     * O .gz e criado no cache do app e quem chama apaga depois do
     * upload; o arquivo original nao e tocado. */
    private static File gzipFile(Context ctx, File src) throws Exception {
        File gz = new File(ctx.getCacheDir(), "recompiled.c.gz");
        try (FileInputStream in = new FileInputStream(src);
             GZIPOutputStream gzOut = new GZIPOutputStream(
                     new FileOutputStream(gz))) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) {
                gzOut.write(buf, 0, n);
            }
        }
        return gz;
    }

    /** Cria ou atualiza um arquivo no repo via API de conteudo.
     *
     * O corpo do PUT e enviado por streaming: o arquivo nunca e carregado
     * inteiro na memoria. A versao anterior fazia base64 do arquivo todo
     * num byte[] (71 MB) + String base64 (~95 MB) + JSONObject com outra
     * copia (~95 MB) — pico de ~260 MB que estourava o heap do app com
     * OutOfMemoryError e crashava, porque o catch so pegava Exception.
     * Aqui o JSON e escrito direto no OutputStream da conexao e o arquivo
     * e codificado em base64 por blocos de 57 KB (multiplo de 3, para o
     * base64 nao quebrar no meio do bloco); o pico fica em poucos KB.
     * O tamanho exato do corpo e calculado antes (o base64 nao tem
     * caracteres que precisem de escape JSON) e informado via
     * setFixedLengthStreamingMode, para o GitHub aceitar o PUT. */
    private static void putFile(Context ctx, String token, String path,
                                File f, String slug) throws Exception {
        // Se o arquivo ja existe, o PUT exige o sha atual.
        String sha = null;
        try {
            JSONObject existing = api(ctx, token, "GET",
                    "/repos/" + OWNER + "/" + REPO + "/contents/" + path,
                    null, 200);
            sha = existing.optString("sha", null);
        } catch (ApiError e) {
            if (e.status != 404) {
                throw e;
            }
        }
        String message = "C gerado de " + slug + " (XboxRecomp app)";
        String prefix = "{\"message\":" + JSONObject.quote(message)
                + ",\"content\":\"";
        String suffix = "\",\"branch\":\"main\""
                + (sha != null ? ",\"sha\":" + JSONObject.quote(sha) : "")
                + "}";
        byte[] prefixBytes = prefix.getBytes(StandardCharsets.UTF_8);
        byte[] suffixBytes = suffix.getBytes(StandardCharsets.UTF_8);
        // base64: 4 caracteres a cada 3 bytes do arquivo.
        long b64Len = ((f.length() + 2) / 3) * 4;
        long totalLen = prefixBytes.length + b64Len + suffixBytes.length;
        apiPutStream(ctx, token,
                "/repos/" + OWNER + "/" + REPO + "/contents/" + path,
                prefixBytes, f, suffixBytes, totalLen);
    }

    /** PUT da API de conteudo com corpo por streaming (sem JSONObject). */
    private static void apiPutStream(Context ctx, String token, String path,
                                     byte[] prefix, File f, byte[] suffix,
                                     long totalLen) throws Exception {
        URL url = new URL(API + path);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("PUT");
        conn.setConnectTimeout(30000);
        // Upload grande pode demorar minutos numa rede movel; o timeout
        // de leitura so conta depois que o envio termina e a resposta
        // comeca a chegar. (O C do MOH agora vai como .gz de poucos MB,
        // mas o envio continua por streaming como antes.)
        conn.setReadTimeout(300000);
        conn.setRequestProperty("Authorization", "Bearer " + token);
        conn.setRequestProperty("Accept", "application/vnd.github+json");
        conn.setRequestProperty("User-Agent", "XboxRecomp-Android-App");
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setDoOutput(true);
        conn.setFixedLengthStreamingMode(totalLen);
        try (OutputStream out = conn.getOutputStream();
             FileInputStream in = new FileInputStream(f)) {
            out.write(prefix);
            // Bloco multiplo de 3: cada bloco vira base64 independente,
            // sem padding no meio; so o ultimo bloco pode ter padding.
            byte[] buf = new byte[57 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) {
                byte[] chunk = (n == buf.length)
                        ? buf : Arrays.copyOf(buf, n);
                out.write(Base64.encodeToString(chunk, Base64.NO_WRAP)
                        .getBytes(StandardCharsets.US_ASCII));
            }
            out.write(suffix);
            out.flush();
        }
        int status = conn.getResponseCode();
        String text = readAll(status >= 400
                ? conn.getErrorStream() : conn.getInputStream());
        conn.disconnect();
        // 201 = arquivo criado, 200 = arquivo atualizado (reenvio).
        if (status != 200 && status != 201) {
            String msg = text;
            try {
                msg = new JSONObject(text).optString("message", text);
            } catch (Exception ignored) {
                // mantem o corpo cru
            }
            if (msg.length() > 300) {
                msg = msg.substring(0, 300) + "...";
            }
            throw new ApiError(status, msg);
        }
    }

    /** Erro da API com o status HTTP, para mensagens legiveis. */
    public static class ApiError extends Exception {
        public final int status;

        public ApiError(int status, String msg) {
            super("GitHub API " + status + ": " + msg);
            this.status = status;
        }
    }

    private static JSONObject api(Context ctx, String token, String method,
                                  String path, String body,
                                  int expectStatus) throws Exception {
        URL url = new URL(API + path);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(30000);
        conn.setReadTimeout(60000);
        conn.setRequestProperty("Authorization", "Bearer " + token);
        conn.setRequestProperty("Accept", "application/vnd.github+json");
        conn.setRequestProperty("User-Agent", "XboxRecomp-Android-App");
        if (body != null) {
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            try (OutputStream out = conn.getOutputStream()) {
                out.write(body.getBytes(StandardCharsets.UTF_8));
            }
        }
        int status = conn.getResponseCode();
        String text = readAll(status >= 400
                ? conn.getErrorStream() : conn.getInputStream());
        conn.disconnect();
        if (status != expectStatus) {
            String msg = text;
            try {
                msg = new JSONObject(text).optString("message", text);
            } catch (Exception ignored) {
                // mantem o corpo cru
            }
            if (msg.length() > 300) {
                msg = msg.substring(0, 300) + "...";
            }
            if (status == 404 && path.contains("/dispatches")) {
                msg = "workflow android-package-game.yml nao encontrado no "
                        + "repositorio (ainda nao criado). " + msg;
            }
            throw new ApiError(status, msg);
        }
        if (text == null || text.isEmpty()) {
            return new JSONObject();
        }
        return new JSONObject(text);
    }

    private static String readAll(InputStream in) throws Exception {
        if (in == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                sb.append(line).append('\n');
            }
        }
        return sb.toString();
    }
}
