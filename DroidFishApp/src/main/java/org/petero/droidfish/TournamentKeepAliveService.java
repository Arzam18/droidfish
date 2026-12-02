package org.petero.droidfish;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import org.petero.droidfish.tournament.TournamentDiagnostics;

/**
 * Foreground process protection while a tournament runner is active.
 * The runner remains owned by TournamentActivity; durable move checkpoints
 * provide recovery if Android still terminates the process.
 */
public final class TournamentKeepAliveService extends Service {
    private static final int NOTIFICATION_ID = 4102;
    private static final String CHANNEL_ID = "droidfish_tournament_running";
    private PowerManager.WakeLock tournamentWakeLock;

    @Override public void onCreate() {
        super.onCreate();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                    "Tournament running", NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("Keeps an active chess tournament process at foreground priority");
            channel.setShowBadge(false);
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) manager.createNotificationChannel(channel);
        }
        PowerManager powerManager = (PowerManager)getSystemService(POWER_SERVICE);
        if (powerManager != null) {
            tournamentWakeLock = powerManager.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK, getPackageName() + ":TournamentCpu");
            tournamentWakeLock.setReferenceCounted(false);
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        // A sticky restart with no intent means Android had already killed the
        // process. Do not display a misleading notification for a runner that
        // no longer exists; the saved game checkpoint is resumed by the Activity.
        if (intent == null) {
            // Android may recreate a START_STICKY service after process death. The
            // Activity-owned runner is gone in that case, so do not hold the CPU
            // awake or advertise a tournament that is no longer running.
            releaseTournamentWakeLock();
            TournamentDiagnostics.record("PROCESS", "foreground_service_restarted_without_runner",
                    "service stopped; saved move checkpoint remains available");
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        Intent openIntent = new Intent(this, TournamentActivity.class);
        openIntent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
            pendingFlags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent contentIntent = PendingIntent.getActivity(this, 0, openIntent, pendingFlags);

        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        builder.setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle(getString(R.string.option_tournament))
                .setContentText("Tournament is running · Tap to return to the board")
                .setContentIntent(contentIntent)
                .setPriority(Notification.PRIORITY_LOW)
                .setOngoing(true);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP)
            builder.setCategory(Notification.CATEGORY_SERVICE);
        Notification notification = builder.build();
        startForeground(NOTIFICATION_ID, notification);
        acquireTournamentWakeLock();
        TournamentDiagnostics.record("PROCESS", "foreground_service_active",
                "notification=true partialWakeLock=" +
                        (tournamentWakeLock != null && tournamentWakeLock.isHeld()));
        return START_STICKY;
    }

    private void acquireTournamentWakeLock() {
        try {
            if (tournamentWakeLock != null && !tournamentWakeLock.isHeld())
                tournamentWakeLock.acquire();
        } catch (RuntimeException error) {
            TournamentDiagnostics.recordError("PROCESS", "partial_wake_lock_acquire_failed", error);
        }
    }

    private void releaseTournamentWakeLock() {
        try {
            if (tournamentWakeLock != null && tournamentWakeLock.isHeld())
                tournamentWakeLock.release();
        } catch (RuntimeException error) {
            TournamentDiagnostics.recordError("PROCESS", "partial_wake_lock_release_failed", error);
        }
    }

    @Override public void onDestroy() {
        releaseTournamentWakeLock();
        TournamentDiagnostics.record("PROCESS", "foreground_service_destroyed", "wakeLockReleased=true");
        stopForeground(true);
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
