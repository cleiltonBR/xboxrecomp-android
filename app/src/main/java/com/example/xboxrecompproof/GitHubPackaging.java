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
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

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
 *      games/<slug>/ na branch main (recompiled.c + recomp_dispatch.c +
 *      recomp_functions.h; API de conteudo, cria ou atualiza com o sha
 *      atual quando ja existe).
 *   3. Dispara o workflow android-package-game.yml via workflow_dispatch
 *      (POST .../dispatches, 204 esperado). O workflow le o C da branch
 *      e monta o jogo; o app mostra o link das Actions para acompanhar.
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

    /** Sobe o C gerado e dispara o workflow. Devolve a URL das Actions. */
    public static String pushAndDispatch(Context ctx, File cFile,
                                        String slug) throws Exception {
        String token = getToken(ctx);
        if (token == null) {
            throw new Exception("Token do GitHub nao configurado. "
                    + "Use \"Configurar GitHub\" primeiro.");
        }
        // O link precisa dos 3 arquivos: o C, a tabela de dispatch
        // (recomp_lookup) e o header com as declaracoes. Todos vivem no
        // mesmo diretorio do C gerado.
        putFile(ctx, token, "games/" + slug + "/recompiled.c", cFile, slug);
        File dir = cFile.getParentFile();
        for (String extra : new String[]{"recomp_dispatch.c",
                "recomp_functions.h"}) {
            File f = new File(dir, extra);
            if (f.isFile()) {
                putFile(ctx, token, "games/" + slug + "/" + extra, f, slug);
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

    /** Cria ou atualiza um arquivo no repo via API de conteudo. */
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
        JSONObject body = new JSONObject();
        body.put("message", "C gerado de " + slug + " (XboxRecomp app)");
        body.put("content", base64File(f));
        body.put("branch", "main");
        if (sha != null) {
            body.put("sha", sha);
        }
        api(ctx, token, "PUT",
                "/repos/" + OWNER + "/" + REPO + "/contents/" + path,
                body.toString(), 201);
    }

    private static String base64File(File f) throws Exception {
        byte[] data;
        try (FileInputStream in = new FileInputStream(f)) {
            data = new byte[(int) f.length()];
            int read = 0;
            while (read < data.length) {
                int n = in.read(data, read, data.length - read);
                if (n < 0) {
                    break;
                }
                read += n;
            }
        }
        return Base64.encodeToString(data, Base64.NO_WRAP);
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
