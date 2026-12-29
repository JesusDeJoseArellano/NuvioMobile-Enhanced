package app.losslesscaster.tv;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import java.io.IOException;
import java.util.Map;

/**
 * Answers for the app while it is closed. When a phone or PC wants to connect, it opens the app and
 * makes room; the caller tries again a moment later. Needs the permission to open over other apps.
 */
public final class Doorman extends Service implements LinkServer.Listener {
    private static final String CHANNEL = "ready";
    private static Doorman running;
    private static boolean appOpen;

    private final Handler main = new Handler(Looper.getMainLooper());
    private LinkServer link;
    private Announcer announcer;
    private WifiManager.MulticastLock multicast;

    /** Starts again with the TV, and after an update. */
    public static final class Boot extends BroadcastReceiver {
        @Override public void onReceive(Context c, Intent i) {
            String action = i.getAction();
            if (Intent.ACTION_BOOT_COMPLETED.equals(action) || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
                start(c);
            }
        }
    }

    static boolean allowed(Context c) {
        return Settings.canDrawOverlays(c);
    }

    static void start(Context c) {
        if (!allowed(c) || running != null) return;
        try {
            c.startForegroundService(new Intent(c, Doorman.class));
        } catch (RuntimeException e) {
            // Android doesn't allow it right now; the app still works while it is open
        }
    }

    /** The app itself listens while it is open, on the same port. */
    static void appOpen(Context c, boolean open) {
        appOpen = open;
        if (running == null) {
            start(c);
        } else if (open) {
            running.leave();
        } else {
            running.listen();
        }
    }

    @Override public void onCreate() {
        super.onCreate();
        running = this;
        NotificationManager m = getSystemService(NotificationManager.class);
        m.createNotificationChannel(new NotificationChannel(CHANNEL, "Ready to cast", NotificationManager.IMPORTANCE_MIN));
        Notification n = new Notification.Builder(this, CHANNEL).setContentTitle("Ready to cast")
                .setSmallIcon(R.drawable.icon).setOngoing(true).build();
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            } else {
                startForeground(1, n);
            }
        } catch (RuntimeException e) {
            stopSelf();
            return;
        }
        if (!appOpen) listen();
    }

    @Override public int onStartCommand(Intent i, int flags, int id) {
        return START_STICKY;
    }

    @Override public IBinder onBind(Intent i) {
        return null;
    }

    @Override public void onDestroy() {
        leave();
        running = null;
        super.onDestroy();
    }

    private void listen() {
        if (link != null || !allowed(this)) return;
        SharedPreferences prefs = getSharedPreferences("receiver", MODE_PRIVATE);
        String id = prefs.getString("id", null);
        String code = prefs.getString("code", null);
        if (id == null || code == null) return;
        String name = MainActivity.deviceName(this);
        try {
            link = new LinkServer(id, name, code, this);
        } catch (IOException e) {
            main.postDelayed(() -> { // the app may still be letting go of the port
                if (running == this && !appOpen) listen();
            }, 3000);
            return;
        }
        link.answerDoor(() -> main.post(this::open));
        link.setJournal(() -> Journal.answer(prefs));
        announcer = new Announcer(this);
        announcer.start(name);
        WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        if (wifi != null) {
            multicast = wifi.createMulticastLock("lossless-caster-door");
            multicast.setReferenceCounted(false);
            multicast.acquire();
        }
    }

    private void leave() {
        if (link == null) return;
        link.close();
        link = null;
        announcer.stop();
        if (multicast != null && multicast.isHeld()) multicast.release();
    }

    private void open() {
        if (appOpen) return;
        leave();
        try {
            startActivity(new Intent(this, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP));
        } catch (RuntimeException e) {
            // listens again below
        }
        main.postDelayed(() -> {
            if (running == this && !appOpen) listen();
        }, 15_000);
    }

    @Override public void onConnected(String app) {}
    @Override public void onDisconnected() {}
    @Override public void onCommand(Map<String, String> command) {}
}
