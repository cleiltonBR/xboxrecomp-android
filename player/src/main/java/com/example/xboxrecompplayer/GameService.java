package com.example.xboxrecompplayer;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Servico em primeiro plano do jogador (7d-3, modelo do port MOH).
 *
 * Mantem o processo do jogo vivo enquanto o app esta em segundo plano
 * (home, rotacao, tela apagada), para um boot/teste longo terminar sem
 * manter a tela acesa. O render thread ja sobrevive a perda de surface
 * (surface destacavel da 7a); o servico e a camada que mantem o
 * processo vivo — sem ele, o sistema pode matar o app em background.
 *
 * - Tipo specialUse: nenhum tipo predefinido de foreground service
 *   cobre um jogo iniciado pelo usuario que precisa continuar rodando
 *   em background. Build debug sideload (sem Play Store); o uso e
 *   declarado no manifest (PROPERTY_SPECIAL_USE_FGS_SUBTYPE).
 * - Sem permissao POST_NOTIFICATIONS para iniciar: a notificacao do
 *   servico e isenta. Se o usuario negar notificacoes, o aviso aparece
 *   no Gerenciador de tarefas; o servico continua rodando.
 * - Partial wake lock mantem a CPU ligada com a tela apagada. So e
 *   segurado enquanto o servico roda; liberado no onDestroy.
 * - Se o servico nao puder iniciar, ele se para e o jogo continua
 *   funcionando so em foreground — nunca um crash.
 * - START_NOT_STICKY: se o sistema matar o servico, ele nao reinicia
 *   sozinho; o usuario inicia o jogo de novo pela UI.
 *
 * Generico: nada especifico do MOH — sem Title ID, sem nome de jogo
 * fixo. O titulo da notificacao usa o slug de assets/game.json
 * (extra "gameSlug" do Intent que inicia o servico); sem slug, usa o
 * rotulo padrao do jogador.
 *
 * Ciclo de vida (GameActivity): inicia no INICIAR JOGO
 * (startBackgroundService) e para na saida (onDestroy) ou pela acao
 * "Parar jogo" da notificacao (ACTION_STOP_GAME -> nativeStop +
 * stopBackgroundService + finish).
 */
public class GameService extends Service {

    public static final String ACTION_STOP_GAME =
            "com.example.xboxrecompplayer.STOP_GAME";
    public static final String EXTRA_GAME_SLUG = "gameSlug";
    public static final int NOTIFICATION_ID = 1;
    private static final String CHANNEL_ID = "xboxrecomp-game-running";

    private PowerManager.WakeLock wakeLock;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // startForeground(int, Notification) sem tipo e deprecado a partir
    // da API 29; o ramo Q+ usa a variante com tipo.
    @SuppressWarnings("deprecation")
    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            PowerManager power =
                    (PowerManager) getSystemService(Context.POWER_SERVICE);
            wakeLock = power.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK, "XboxRecomp:BackgroundGame");
            try {
                wakeLock.acquire();
            } catch (Exception e) {
                appendServiceLog("Background: wake lock acquire failed: " + e);
            }
        } catch (Exception e) {
            appendServiceLog("Background: wake lock unavailable: " + e);
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                        NOTIFICATION_ID, buildNotification(intent),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIFICATION_ID, buildNotification(intent));
            }
            appendServiceLog(
                    "Background: service started; game keeps running in background");
        } catch (Exception e) {
            // Sem foreground service (start recusado): nao derrubar o
            // jogo — ele continua funcionando so em foreground.
            appendServiceLog("Background: service failed to start (" + e
                    + "); game continues in foreground only");
            try {
                if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
            } catch (Exception ignored) {
            }
            wakeLock = null;
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Exception ignored) {
        }
        wakeLock = null;
        appendServiceLog("Background: service stopped");
        super.onDestroy();
    }

    private Notification buildNotification(Intent intent) {
        NotificationManager manager =
                (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "Jogo em segundo plano",
                    NotificationManager.IMPORTANCE_LOW);
            channel.setDescription(
                    "Mostra que o jogo continua rodando enquanto o app "
                    + "está em segundo plano.");
            manager.createNotificationChannel(channel);
        }
        String slug = intent != null
                ? intent.getStringExtra(EXTRA_GAME_SLUG) : null;
        String title = (slug != null && !slug.isEmpty())
                ? "XboxRecomp " + slug : "XboxRecomp Player";
        PendingIntent openApp = PendingIntent.getActivity(
                this, 0,
                new Intent(this, GameActivity.class)
                        .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stopGame = PendingIntent.getActivity(
                this, 1,
                new Intent(this, GameActivity.class)
                        .setAction(ACTION_STOP_GAME)
                        .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle(title)
                .setContentText(
                        "Jogo rodando em segundo plano — toque para voltar.")
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentIntent(openApp)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(
                        android.graphics.drawable.Icon.createWithResource(
                                this, android.R.drawable.ic_media_pause),
                        "Parar jogo", stopGame).build())
                .build();
    }

    /** Linha com timestamp no mesmo player-runtime.log do JNI. Estatico
     * para a GameActivity registrar o pedido/falha de start do servico.
     * Nunca derruba o chamador. */
    public static void appendServiceLog(Context context, String message) {
        try {
            File log = new File(context.getFilesDir(), "player-runtime.log");
            String stamp = new SimpleDateFormat(
                    "yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(new Date());
            java.io.FileWriter w = new java.io.FileWriter(log, true);
            try {
                w.write(stamp + " " + message + "\n");
            } finally {
                w.close();
            }
        } catch (Exception ignored) {
        }
    }

    private void appendServiceLog(String message) {
        appendServiceLog(this, message);
    }
}
