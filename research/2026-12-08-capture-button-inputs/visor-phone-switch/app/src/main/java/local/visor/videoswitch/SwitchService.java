package local.visor.videoswitch;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.VibratorManager;
import android.util.Log;
import android.service.quicksettings.TileService;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.net.Proxy;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;

import static local.visor.videoswitch.VisorLink.json;

public class SwitchService extends Service {
    static final String TAG = "VisorSwitch";
    private static final String CHANNEL = "profile_switch";
    private static final String STOP = "local.visor.videoswitch.STOP";
    private static final String SWITCH = "local.visor.videoswitch.SWITCH";
    static final String RESOLUTION = "resolution_and_framerate";
    private static final int NOTIFICATION = 101;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    private final OkHttpClient http = new OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
            .followRedirects(false).followSslRedirects(false).pingInterval(30, TimeUnit.SECONDS).build();
    private SharedPreferences preferences;
    private volatile VisorLink link;
    private String activeToken;
    private String lastGlassesLink;
    private boolean visorBound;
    private boolean ready;
    private volatile boolean destroyed;
    private ToneGenerator tone;
    private GlassesTone glassesTone;
    private final ServiceConnection visorProcess = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) { }
        @Override public void onServiceDisconnected(ComponentName name) { }
    };

    @Override public void onCreate() {
        super.onCreate();
        preferences = SwitchActivity.preferences(this);
        NotificationChannel channel = new NotificationChannel(CHANNEL, "Video switch", NotificationManager.IMPORTANCE_LOW);
        channel.setShowBadge(false);
        channel.setSound(null, null);
        channel.enableVibration(false);
        getSystemService(NotificationManager.class).createNotificationChannel(channel);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && STOP.equals(intent.getAction())) {
            preferences.edit().putBoolean("enabled", false).putString("status", "Stopped").apply();
            stopSelf();
            return START_NOT_STICKY;
        }
        boolean manual = intent != null && SWITCH.equals(intent.getAction());
        long started = SystemClock.elapsedRealtime();
        String token = preferences.getString("token", "");
        if (token.isEmpty() || !preferences.getBoolean("enabled", false)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        String displayed = link == null ? "Connecting to Visor…" : preferences.getString("status", "Connecting to Visor…");
        startForeground(NOTIFICATION, notification(displayed), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        if (!visorBound) {
            Intent visor = new Intent("com.macedonga.visor.kit.action.BIND")
                    .setComponent(new ComponentName("com.macedonga.visor", "com.macedonga.visor.outside.KitService"));
            visorBound = bindService(visor, visorProcess, Context.BIND_AUTO_CREATE);
        }
        enqueue(() -> {
            if (link == null || !token.equals(activeToken)) connect(token);
            if (manual) {
                if (ready) attemptSwitch(link, started);
                else status("Connecting to Visor. Tap Switch again when ready.");
            }
        });
        return START_STICKY;
    }

    private void connect(String token) {
        dropLink();
        status("Connecting to Visor…");
        activeToken = token;
        link = new VisorLink(this);
        link.connect(http, token);
    }

    void ready(VisorLink source) {
        enqueue(() -> {
            if (link != source) return;
            try {
                JSONObject welcome = source.call("kit.hello", json("protocol", 1, "kit", "Visor Video Switch"));
                JSONArray grants = welcome.optJSONArray("granted");
                if (grants != null && (!contains(grants, "state") || !contains(grants, "settings"))) {
                    dropLink();
                    status("Grant Status and Settings in Visor.");
                    return;
                }
                source.call("kit.subscribe", json("topic", "glasses.status", "params", json()));
                source.call("kit.subscribe", json("topic", "settings.changes", "params", json("keys", new JSONArray().put(RESOLUTION))));
                ready = true;
                if (grants == null || contains(grants, "raw")) {
                    try {
                        source.call("kit.subscribe", json("topic", "raw.messages", "params", json("service", 28)));
                    } catch (IOException error) {
                        assistantUnavailable(source);
                    }
                }
            } catch (Exception error) {
                disconnected(source, "Waiting for Visor on this phone…");
            }
        });
    }

    private static boolean contains(JSONArray options, String scope) {
        for (int index = 0; index < options.length(); index++) {
            if (scope.equals(options.optString(index))) return true;
        }
        return false;
    }

    void glassesLink(VisorLink source, String state) {
        enqueue(() -> {
            if (link != source || state.equals(lastGlassesLink)) return;
            lastGlassesLink = state;
            if (state.equals("connected")) {
                try {
                    JSONObject profile = source.call("settings.get", json("key", RESOLUTION));
                    profileChanged(source, profile);
                } catch (Exception ignored) {
                    // The Switch action checks the live profile again before making a change.
                }
                status("Ready to switch video profiles");
            } else {
                status("Waiting for the glasses to connect…");
            }
        });
    }

    void profileChanged(VisorLink source, JSONObject profile) {
        enqueue(() -> {
            if (link != source || profile.optBoolean("pending")) return;
            preferences.edit().putString("profile", profile.optString("value")).apply();
            refreshTile();
        });
    }

    void assistantUnavailable(VisorLink source) {
        enqueue(() -> {
            if (link == source && ready && preferences.getBoolean("assistant_trigger", true)) {
                status("Phone switch ready. Action Button requires Visor Developer mode and Raw protocol access.");
            }
        });
    }

    void wake(VisorLink source) {
        long started = SystemClock.elapsedRealtime();
        enqueue(() -> {
            if (link == source && ready && preferences.getBoolean("assistant_trigger", true)) attemptSwitch(source, started);
        });
    }

    private void attemptSwitch(VisorLink source, long started) {
        try {
            switchProfile(source, started);
        } catch (Exception error) {
            Log.w(TAG, "switch failed: " + error.getMessage());
            status(error instanceof IOException ? error.getMessage() : "Visor could not confirm a switch.");
        }
    }

    static Intent switchIntent(Context context) {
        return new Intent(context, SwitchService.class).setAction(SWITCH);
    }

    private void switchProfile(VisorLink source, long started) throws Exception {
        JSONObject state = source.call("glasses.status", json());
        if (!"connected".equals(state.optString("link")) || !Boolean.FALSE.equals(state.opt("recording"))) {
            throw new IOException("Switch skipped. The glasses must be connected and idle.");
        }
        JSONObject current = source.call("settings.get", json("key", RESOLUTION));
        JSONObject stabilization = source.call("settings.get", json("key", "eis_mode"));
        if (!"0".equals(stabilization.optString("value")) || stabilization.optBoolean("pending")) {
            throw new IOException("Set Video stabilization to Auto-select in Visor.");
        }
        String value = current.optString("value");
        if ((!value.equals("0") && !value.equals("1")) || current.optBoolean("pending") || !current.optBoolean("writable")) {
            throw new IOException("Select 1080p/30 or 3K/30 in Visor first.");
        }
        String target = value.equals("0") ? "1" : "0";
        if (!offers(current.optJSONArray("options"), target)) {
            throw new IOException("The other profile is unavailable for this pair.");
        }
        source.call("settings.set", json("key", RESOLUTION, "value", target));
        long deadline = SystemClock.elapsedRealtime() + 5000;
        do {
            JSONObject applied = source.call("settings.get", json("key", RESOLUTION));
            if (target.equals(applied.optString("value")) && !applied.optBoolean("pending")) {
                boolean high = target.equals("1");
                preferences.edit().putString("profile", target).apply();
                status((high ? "3K/30" : "1080p/30 Auto-select") + " ready · " + (SystemClock.elapsedRealtime() - started) + " ms");
                Log.i(TAG, "switched to " + (high ? "3K/30" : "1080p/30") + " in " + (SystemClock.elapsedRealtime() - started) + " ms");
                main.post(() -> feedback(high));
                return;
            }
            Thread.sleep(50);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new IOException("Visor did not confirm the new profile. Check it before recording.");
    }

    private static boolean offers(JSONArray choices, String value) {
        if (choices == null) return false;
        for (int index = 0; index < choices.length(); index++) {
            JSONObject item = choices.optJSONObject(index);
            if (item != null && value.equals(item.optString("value"))) return true;
        }
        return false;
    }

    void disconnected(VisorLink source, String reason) {
        enqueue(() -> {
            if (link != source) return;
            dropLink();
            if (reason.equals("scope_denied")) {
                status("Grant Status, Settings, and Raw protocol in Visor.");
                return;
            }
            if (reason.equals("Visor rejected the program token.")) {
                status(reason);
                return;
            }
            if (reason.equals("refused")) {
                status("Turn on Visor Developer mode and start again.");
                return;
            }
            status("Waiting for Visor on this phone…");
            String token = activeToken;
            worker.schedule(() -> {
                if (!destroyed && link == null && token.equals(activeToken)) connect(token);
            }, 8, TimeUnit.SECONDS);
        });
    }

    private void dropLink() {
        VisorLink previous = link;
        link = null;
        lastGlassesLink = null;
        ready = false;
        if (previous != null) previous.close();
    }

    private void enqueue(Runnable task) {
        if (destroyed) return;
        try {
            worker.execute(task);
        } catch (RejectedExecutionException ignored) {
            // The Android service was closed before this callback arrived.
        }
    }

    private void status(String text) {
        Log.i(TAG, "status: " + text);
        main.post(() -> {
            if (destroyed) return;
            preferences.edit().putString("status", text).apply();
            getSystemService(NotificationManager.class).notify(NOTIFICATION, notification(text));
            refreshTile();
        });
    }

    private void refreshTile() {
        TileService.requestListeningState(this, new ComponentName(this, ProfileTile.class));
    }

    private Notification notification(String text) {
        PendingIntent screen = PendingIntent.getActivity(this, 0, new Intent(this, SwitchActivity.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, SwitchService.class).setAction(STOP), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent toggle = PendingIntent.getForegroundService(this, 2, switchIntent(this), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle("Visor Video Switch")
                .setContentText(text)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(screen)
                .addAction(new Notification.Action.Builder(null, "Switch profile", toggle).build())
                .addAction(new Notification.Action.Builder(null, "Stop", stop).build())
                .build();
    }

    private void feedback(boolean high) {
        if (destroyed) return;
        switch (preferences.getInt("feedback", 0)) {
            case 1 -> vibrate(high);
            case 2 -> {
                try {
                    if (tone == null) tone = new ToneGenerator(AudioManager.STREAM_NOTIFICATION, 40);
                    tone.startTone(high ? ToneGenerator.TONE_PROP_BEEP2 : ToneGenerator.TONE_PROP_BEEP, 180);
                } catch (RuntimeException ignored) {
                    // The profile is confirmed even on phones without a tone output.
                }
            }
            case 3 -> {
                if (glassesTone == null) glassesTone = new GlassesTone(this, main);
                glassesTone.play(high, () -> vibrate(high));
            }
            default -> { }
        }
    }

    private void vibrate(boolean high) {
        getSystemService(VibratorManager.class).getDefaultVibrator().vibrate(high
                ? VibrationEffect.createWaveform(new long[]{0, 55, 65, 55}, -1)
                : VibrationEffect.createOneShot(70, VibrationEffect.DEFAULT_AMPLITUDE));
    }

    @Override public void onDestroy() {
        destroyed = true;
        if (link != null) link.close();
        worker.shutdownNow();
        http.connectionPool().evictAll();
        http.dispatcher().executorService().shutdownNow();
        if (tone != null) tone.release();
        if (glassesTone != null) glassesTone.close();
        if (visorBound) unbindService(visorProcess);
        refreshTile();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
