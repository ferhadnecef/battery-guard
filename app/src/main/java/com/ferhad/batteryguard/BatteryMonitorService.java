package com.ferhad.batteryguard;

import android.app.Activity;
import android.app.AlarmManager;
import android.app.Application;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.content.res.AssetFileDescriptor;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.Icon;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.Settings;
import android.widget.Toast;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.reflect.Method;

/**
 * Battery Full Charge Monitor Service (Sketchware Pro compileSdk 34+ compatible, zero AndroidX).
 * - Monitors live battery level, charging state, plug source, temperature, voltage.
 * - Triggers built-in assets/alarm_full.mp3 OR user-selected custom audio (filesDir/custom_alarm.audio).
 * - Supports target threshold (80/85/90/95/100%), loop vs play-once, vibration, alarm/notification stream.
 * - Auto-stops alarm the moment the charger is unplugged.
 * - Clean Honor Magic Capsule & Android 16 Live Updates notification.
 * - Zero Activity memory leaks via Application.ActivityLifecycleCallbacks.
 */
public class BatteryMonitorService extends Service {

    public static final String PREFS_NAME = "battery_guard_prefs";
    public static final String KEY_TARGET = "target_pct";
    public static final String KEY_DELAY_MIN = "delay_min";
    public static final String KEY_LOOP = "loop_sound";
    public static final String KEY_VIBRATE = "vibrate";
    public static final String KEY_ALARM_STREAM = "alarm_stream";
    public static final String KEY_CUSTOM_NAME = "custom_melody_name";
    private static final String KEY_DELAY_END_ELAPSED = "delay_end_elapsed_ms";
    private static final String KEY_DELAY_SAVED_ELAPSED = "delay_saved_elapsed_ms";
    private static final String KEY_DELAY_BOOT_COUNT = "delay_boot_count";
    private static final String KEY_ALERTED_CYCLE = "alerted_this_charge";
    private static final String KEY_ARMED = "armed_auto_charge";
    public static final String CUSTOM_AUDIO_FILENAME = "custom_alarm.audio";
    public static final String BUILTIN_AUDIO_ASSET = "alarm_full.mp3";

    public static final String ACTION_START = "com.my.batteryguard.action.START";
    public static final String ACTION_STOP = "com.my.batteryguard.action.STOP";
    public static final String ACTION_STOP_ALARM = "com.my.batteryguard.action.STOP_ALARM";
    public static final String ACTION_TEST_SOUND = "com.my.batteryguard.action.TEST_SOUND";
    public static final String ACTION_SETTINGS_CHANGED = "com.my.batteryguard.action.SETTINGS_CHANGED";
    public static final String ACTION_DELAY_EXPIRED = "com.my.batteryguard.action.DELAY_EXPIRED";
    public static final String ACTION_KEEPALIVE_TICK = "com.my.batteryguard.action.KEEPALIVE_TICK";
    private static final String EXTRA_FRESH_USER_START = "extra_fresh_user_start";
    private static final String BUILTIN_CACHE_FILENAME = "builtin_alarm.mp3";
    private static final int DELAY_ALARM_REQ_CODE = 2099;
    private static final int KEEPALIVE_ALARM_REQ_CODE = 2100;
    private static final long BATTERY_POLL_MS = 15000L;
    private static final long KEEPALIVE_INTERVAL_MS = 60000L;

    public static final String CHANNEL_MONITOR = "battery_guard_monitor_ch";
    public static final String CHANNEL_ALERT = "battery_guard_alert_ch";
    private static final int NOTIFICATION_ID = 2001;
    private static final int FLAG_PROMOTED_ONGOING = 0x20000000;
    private static final int CAPSULE_ACCENT_COLOR = 0xFFF2F2F7;

    public interface StateListener {
        void onBatteryState();
    }

    public static volatile boolean isMonitoring = false;
    public static volatile boolean serviceAlive = false;
    public static volatile boolean isAlarmRinging = false;
    public static volatile boolean isTestingSound = false;
    public static volatile long delayEndElapsedMs = 0L;
    public static volatile int lastLevel = -1;
    public static volatile boolean lastCharging = false;
    public static volatile String lastPlugType = "От батареи";
    public static volatile float lastTempC = 0f;
    public static volatile float lastVoltageV = 0f;
    public static volatile String lastError = "";
    public static volatile StateListener listener = null;

    private static MediaPlayer previewPlayer = null;
    private static Ringtone fallbackRingtone = null;
    private static Object activeAudioFocusReq = null;
    private static final Handler mainHandler = new Handler(Looper.getMainLooper());

    public static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public static int getTargetPct(Context ctx) {
        int v = prefs(ctx).getInt(KEY_TARGET, 100);
        if (v < 50) v = 50;
        if (v > 100) v = 100;
        return v;
    }

    public static int getDelayMin(Context ctx) {
        int v = prefs(ctx).getInt(KEY_DELAY_MIN, 5);
        if (v < 0) v = 0;
        if (v > 60) v = 60;
        return v;
    }

    public static long currentDelayRemainingMs() {
        long end = delayEndElapsedMs;
        if (!isMonitoring || end <= 0L) return 0L;
        long rem = end - android.os.SystemClock.elapsedRealtime();
        return rem > 0L ? rem : 0L;
    }

    public static boolean getLoopSound(Context ctx) {
        return prefs(ctx).getBoolean(KEY_LOOP, true);
    }

    public static boolean getVibrate(Context ctx) {
        return prefs(ctx).getBoolean(KEY_VIBRATE, true);
    }

    public static boolean getAlarmStream(Context ctx) {
        return prefs(ctx).getBoolean(KEY_ALARM_STREAM, true);
    }

    public static boolean hasCustomMelody(Context ctx) {
        File f = new File(ctx.getApplicationContext().getFilesDir(), CUSTOM_AUDIO_FILENAME);
        return f.exists() && f.length() > 128;
    }

    public static String getMelodyName(Context ctx) {
        if (hasCustomMelody(ctx)) {
            String n = prefs(ctx).getString(KEY_CUSTOM_NAME, "");
            if (n != null) {
                n = n.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ').trim();
                if (!n.isEmpty()) return n;
            }
            return "Своя мелодия";
        }
        return "Встроенная (100%)";
    }

    public static void clearCustomMelody(Context ctx) {
        try {
            File f = new File(ctx.getApplicationContext().getFilesDir(), CUSTOM_AUDIO_FILENAME);
            if (f.exists()) f.delete();
        } catch (Throwable ignored) {}
        prefs(ctx).edit().remove(KEY_CUSTOM_NAME).apply();
        notifyListenerStatic();
    }

    private static int currentBootCount(Context ctx) {
        if (ctx == null || Build.VERSION.SDK_INT < 24) return -1;
        try {
            return Settings.Global.getInt(ctx.getApplicationContext().getContentResolver(), Settings.Global.BOOT_COUNT, -1);
        } catch (Throwable ignored) {
            return -1;
        }
    }

    public static boolean isArmed(Context ctx) {
        return prefs(ctx).getBoolean(KEY_ARMED, false);
    }

    private static void setArmed(Context ctx, boolean armed) {
        try { prefs(ctx).edit().putBoolean(KEY_ARMED, armed).apply(); } catch (Throwable ignored) {}
    }

    public static boolean getPersistedAlerted(Context ctx) {
        if (ctx == null) return false;
        try { return prefs(ctx).getBoolean(KEY_ALERTED_CYCLE, false); } catch (Throwable ignored) { return false; }
    }

    public static void setPersistedAlerted(Context ctx, boolean val) {
        if (ctx == null) return;
        try { prefs(ctx).edit().putBoolean(KEY_ALERTED_CYCLE, val).apply(); } catch (Throwable ignored) {}
    }

    public static void savePersistedDelay(Context ctx, long endElapsedMs) {
        if (ctx == null) return;
        try {
            long nowElapsed = android.os.SystemClock.elapsedRealtime();
            prefs(ctx).edit()
                .putLong(KEY_DELAY_END_ELAPSED, endElapsedMs)
                .putLong(KEY_DELAY_SAVED_ELAPSED, nowElapsed)
                .putInt(KEY_DELAY_BOOT_COUNT, currentBootCount(ctx))
                .apply();
        } catch (Throwable ignored) {}
    }

    public static void clearPersistedDelay(Context ctx) {
        if (ctx == null) return;
        try {
            prefs(ctx).edit()
                .remove(KEY_DELAY_END_ELAPSED)
                .remove(KEY_DELAY_SAVED_ELAPSED)
                .remove(KEY_DELAY_BOOT_COUNT)
                .apply();
        } catch (Throwable ignored) {}
    }

    /**
     * Restores persisted delay deadline within the same boot:
     * returns >1L for active remaining deadline (elapsedRealtime),
     * returns 1L if the deadline already expired (should trigger alarm immediately),
     * returns 0L if no valid deadline exists.
     */
    public static long restorePersistedDelayEnd(Context ctx) {
        if (ctx == null) return 0L;
        try {
            SharedPreferences sp = prefs(ctx);
            int curBoot = currentBootCount(ctx);
            int savedBoot = sp.getInt(KEY_DELAY_BOOT_COUNT, -2);
            boolean sameBoot = (curBoot < 0) || (savedBoot == curBoot);
            long nowElapsed = android.os.SystemClock.elapsedRealtime();
            long savedElapsed = sp.getLong(KEY_DELAY_SAVED_ELAPSED, 0L);
            long savedEnd = sp.getLong(KEY_DELAY_END_ELAPSED, 0L);
            if (!sameBoot || savedElapsed <= 0L || nowElapsed < savedElapsed || savedEnd <= 0L) {
                return 0L;
            }
            long rem = savedEnd - nowElapsed;
            if (rem <= 1000L) return 1L;
            if (rem <= 60L * 60000L) return savedEnd;
            return 0L;
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    public static boolean isIgnoringBatteryOpt(Context ctx) {
        if (ctx == null || Build.VERSION.SDK_INT < 23) return true;
        try {
            PowerManager pm = (PowerManager) ctx.getApplicationContext().getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(ctx.getApplicationContext().getPackageName());
        } catch (Throwable ignored) {
            return true;
        }
    }

    public static void readSnapshotOnly(Context ctx) {
        try {
            IntentFilter f = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
            Intent bi = ctx.getApplicationContext().registerReceiver(null, f);
            if (bi != null) parseBatteryIntent(bi);
        } catch (Throwable ignored) {}
    }

    public static void readSnapshot(Context ctx) {
        readSnapshotOnly(ctx);
        boolean armed = isArmed(ctx);
        isMonitoring = serviceAlive || armed;
        if (armed && !serviceAlive) {
            if (lastCharging) {
                startForegroundFromTrigger(ctx);
            } else {
                ChargeTriggerJobService.ensureScheduled(ctx);
            }
        }
    }

    private static void parseBatteryIntent(Intent bi) {
        int level = bi.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = bi.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        if (level >= 0 && scale > 0) {
            lastLevel = Math.max(0, Math.min(100, (level * 100) / scale));
        }
        int status = bi.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN);
        int plugged = bi.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
        lastCharging = (plugged != 0) ||
            (status == BatteryManager.BATTERY_STATUS_CHARGING) ||
            (status == BatteryManager.BATTERY_STATUS_FULL);

        if (plugged == BatteryManager.BATTERY_PLUGGED_AC) {
            lastPlugType = "От сети";
        } else if (plugged == BatteryManager.BATTERY_PLUGGED_USB) {
            lastPlugType = "От USB";
        } else if (plugged == BatteryManager.BATTERY_PLUGGED_WIRELESS) {
            lastPlugType = "Беспроводная";
        } else if (lastCharging) {
            lastPlugType = "Зарядка";
        } else {
            lastPlugType = "От батареи";
        }

        int temp = bi.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0);
        lastTempC = temp / 10f;
        int volt = bi.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0);
        lastVoltageV = volt > 100 ? (volt / 1000f) : volt;
    }

    private static void showErrorToast(final Context ctx, final String msg) {
        if (ctx == null || msg == null || msg.isEmpty()) return;
        final Context appCtx = ctx.getApplicationContext();
        mainHandler.post(new Runnable() {
            @Override public void run() {
                try { Toast.makeText(appCtx, msg, Toast.LENGTH_LONG).show(); } catch (Throwable ignored) {}
            }
        });
    }

    public static void startMonitoring(Context ctx) {
        lastError = "";
        stopPreviewSound();
        try {
            IntentFilter f = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
            Intent bi = ctx.getApplicationContext().registerReceiver(null, f);
            if (bi != null) parseBatteryIntent(bi);
        } catch (Throwable ignored) {}

        setArmed(ctx, true);
        isMonitoring = true;

        if (!lastCharging) {
            // Off charger: arm JobScheduler with zero persistent notification in status bar
            setPersistedAlerted(ctx, false);
            clearPersistedDelay(ctx);
            if (!ChargeTriggerJobService.schedule(ctx, 0L)) {
                setArmed(ctx, false);
                isMonitoring = false;
                notifyListenerStatic();
                showErrorToast(ctx, lastError.isEmpty() ? "Не удалось включить автостарт" : lastError);
                return;
            }
            notifyListenerStatic();
            if (!isIgnoringBatteryOpt(ctx)) {
                showErrorToast(ctx, "Автостарт включён · для надёжности отключите оптимизацию батареи в настройках");
            } else {
                showErrorToast(ctx, "Автостарт включён · запустится при подключении зарядки");
            }
            return;
        }

        if (!startForegroundInternal(ctx, true)) {
            setArmed(ctx, false);
            isMonitoring = false;
            isAlarmRinging = false;
            delayEndElapsedMs = 0L;
            ChargeTriggerJobService.cancel(ctx);
            notifyListenerStatic();
            showErrorToast(ctx, lastError);
        }
    }

    public static boolean startForegroundFromTrigger(Context ctx) {
        return startForegroundInternal(ctx, false);
    }

    private static boolean startForegroundInternal(Context ctx, boolean freshUserStart) {
        if (ctx == null) return false;
        Intent i = new Intent(ctx.getApplicationContext(), BatteryMonitorService.class);
        i.setAction(ACTION_START);
        i.putExtra(EXTRA_FRESH_USER_START, freshUserStart);
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                ctx.getApplicationContext().startForegroundService(i);
            } else {
                ctx.getApplicationContext().startService(i);
            }
            return true;
        } catch (Throwable e) {
            lastError = "Не удалось запустить сервис: " + e.getClass().getSimpleName();
            try {
                ctx.getApplicationContext().startService(i);
                lastError = "";
                return true;
            } catch (Throwable e2) {
                lastError = "Не удалось запустить сервис: " + e2.getClass().getSimpleName();
                return false;
            }
        }
    }

    public static void playSoundOnceExternal(Context ctx, MediaPlayer.OnCompletionListener onDone, MediaPlayer.OnErrorListener onErr) {
        if (ctx == null) return;
        stopPreviewSound();
        requestAudioFocusStatic(ctx.getApplicationContext(), getAlarmStream(ctx));
        try {
            MediaPlayer mp = createConfiguredPlayer(ctx.getApplicationContext(), false, getAlarmStream(ctx));
            if (mp != null) {
                previewPlayer = mp;
                isAlarmRinging = true;
                mp.setOnCompletionListener(onDone);
                mp.setOnErrorListener(onErr);
                mp.start();
                notifyListenerStatic();
                return;
            }
        } catch (Throwable e) {
            lastError = "Ошибка сигнала: " + e.getMessage();
            if (playSystemRingtoneFallback(ctx.getApplicationContext())) {
                isAlarmRinging = true;
                notifyListenerStatic();
                return;
            }
            isAlarmRinging = false;
            showErrorToast(ctx, lastError);
            notifyListenerStatic();
        }
    }

    public static void postFallbackAlertNotification(Context ctx) {
        if (ctx == null) return;
        try {
            Context appCtx = ctx.getApplicationContext();
            NotificationManager manager = (NotificationManager) appCtx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager == null) return;
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel chAlert = new NotificationChannel(
                    CHANNEL_ALERT,
                    "Сигнал полного заряда",
                    NotificationManager.IMPORTANCE_HIGH
                );
                chAlert.setSound(null, null);
                chAlert.enableVibration(false);
                chAlert.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
                manager.createNotificationChannel(chAlert);
            }
            int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) piFlags |= PendingIntent.FLAG_IMMUTABLE;
            Intent openIntent = new Intent(appCtx, MainActivity.class);
            openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            PendingIntent openPi = PendingIntent.getActivity(appCtx, 0, openIntent, piFlags);

            Notification.Builder b = (Build.VERSION.SDK_INT >= 26)
                ? new Notification.Builder(appCtx, CHANNEL_ALERT)
                : new Notification.Builder(appCtx);
            int pct = lastLevel >= 0 ? lastLevel : getTargetPct(appCtx);
            b.setSmallIcon(R.drawable.ic_battery_guard)
             .setContentTitle("Заряд " + pct + "% · Пора отключить")
             .setContentText("Достигнут порог " + getTargetPct(appCtx) + "% · отключите кабель")
             .setAutoCancel(true)
             .setCategory(Notification.CATEGORY_ALARM)
             .setVisibility(Notification.VISIBILITY_PUBLIC)
             .setContentIntent(openPi);
            manager.notify(NOTIFICATION_ID, b.build());
        } catch (Throwable ignored) {}
    }

    public static void cancelFallbackAlertNotification(Context ctx) {
        if (ctx == null) return;
        try {
            NotificationManager manager = (NotificationManager) ctx.getApplicationContext().getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager != null) manager.cancel(NOTIFICATION_ID);
        } catch (Throwable ignored) {}
    }

    @SuppressWarnings("deprecation")
    private static void requestAudioFocusStatic(Context appCtx, boolean useAlarmStream) {
        if (appCtx == null) return;
        try {
            AudioManager am = (AudioManager) appCtx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            int usage = resolveEffectiveUsage(appCtx, useAlarmStream);
            if (Build.VERSION.SDK_INT >= 26) {
                AudioAttributes aa = new AudioAttributes.Builder()
                    .setUsage(usage)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build();
                AudioFocusRequest req = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(aa)
                    .build();
                activeAudioFocusReq = req;
                am.requestAudioFocus(req);
            } else {
                int stream = (usage == AudioAttributes.USAGE_ALARM) ? AudioManager.STREAM_ALARM
                    : (usage == AudioAttributes.USAGE_MEDIA ? AudioManager.STREAM_MUSIC : AudioManager.STREAM_NOTIFICATION);
                am.requestAudioFocus(null, stream, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK);
            }
        } catch (Throwable ignored) {}
    }

    @SuppressWarnings("deprecation")
    private static void abandonAudioFocusStatic(Context appCtx) {
        if (appCtx == null) return;
        try {
            AudioManager am = (AudioManager) appCtx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            if (Build.VERSION.SDK_INT >= 26 && activeAudioFocusReq instanceof AudioFocusRequest) {
                am.abandonAudioFocusRequest((AudioFocusRequest) activeAudioFocusReq);
            } else {
                am.abandonAudioFocus(null);
            }
        } catch (Throwable ignored) {
        } finally {
            activeAudioFocusReq = null;
        }
    }

    private static int resolveEffectiveUsage(Context appCtx, boolean useAlarmStream) {
        int preferred = useAlarmStream ? AudioAttributes.USAGE_ALARM : AudioAttributes.USAGE_NOTIFICATION;
        if (appCtx == null) return preferred;
        try {
            AudioManager am = (AudioManager) appCtx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return preferred;
            if (useAlarmStream) {
                if (am.getStreamVolume(AudioManager.STREAM_ALARM) > 0) return AudioAttributes.USAGE_ALARM;
                if (am.getStreamVolume(AudioManager.STREAM_MUSIC) > 0) return AudioAttributes.USAGE_MEDIA;
                if (am.getStreamVolume(AudioManager.STREAM_NOTIFICATION) > 0) return AudioAttributes.USAGE_NOTIFICATION;
                return AudioAttributes.USAGE_ALARM;
            } else {
                if (am.getStreamVolume(AudioManager.STREAM_NOTIFICATION) > 0) return AudioAttributes.USAGE_NOTIFICATION;
                if (am.getStreamVolume(AudioManager.STREAM_ALARM) > 0) return AudioAttributes.USAGE_ALARM;
                if (am.getStreamVolume(AudioManager.STREAM_MUSIC) > 0) return AudioAttributes.USAGE_MEDIA;
                return AudioAttributes.USAGE_NOTIFICATION;
            }
        } catch (Throwable ignored) {
            return preferred;
        }
    }

    private static boolean playSystemRingtoneFallback(Context appCtx) {
        stopSystemRingtoneFallback();
        if (appCtx == null) return false;
        try {
            Uri uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM);
            if (uri == null) uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
            if (uri == null) return false;
            Ringtone r = RingtoneManager.getRingtone(appCtx, uri);
            if (r == null) return false;
            if (Build.VERSION.SDK_INT >= 21) {
                r.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(resolveEffectiveUsage(appCtx, getAlarmStream(appCtx)))
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build());
            }
            fallbackRingtone = r;
            r.play();
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void stopSystemRingtoneFallback() {
        Ringtone r = fallbackRingtone;
        fallbackRingtone = null;
        if (r != null) {
            try { if (r.isPlaying()) r.stop(); } catch (Throwable ignored) {}
        }
    }

    @SuppressWarnings("deprecation")
    public static void vibrateExternal(Context ctx, boolean enable, boolean loop) {
        if (ctx == null) return;
        try {
            Vibrator vib = (Vibrator) ctx.getApplicationContext().getSystemService(Context.VIBRATOR_SERVICE);
            if (vib == null || !vib.hasVibrator()) return;
            if (!enable) {
                vib.cancel();
                return;
            }
            long[] pattern = new long[]{0, 450, 350, 450, 900};
            int repeat = loop ? 0 : -1;
            if (Build.VERSION.SDK_INT >= 26) {
                vib.vibrate(VibrationEffect.createWaveform(pattern, repeat));
            } else {
                vib.vibrate(pattern, repeat);
            }
        } catch (Throwable ignored) {}
    }

    public static void stopFallbackAlarmExternal(Context ctx) {
        isAlarmRinging = false;
        stopPreviewSound();
        stopSystemRingtoneFallback();
        vibrateExternal(ctx, false, false);
        abandonAudioFocusStatic(ctx != null ? ctx.getApplicationContext() : null);
        cancelFallbackAlertNotification(ctx);
        notifyListenerStatic();
    }

    public static void stopMonitoring(Context ctx) {
        stopPreviewSound();
        stopSystemRingtoneFallback();
        vibrateExternal(ctx, false, false);
        abandonAudioFocusStatic(ctx != null ? ctx.getApplicationContext() : null);
        cancelFallbackAlertNotification(ctx);
        setArmed(ctx, false);
        setPersistedAlerted(ctx, false);
        clearPersistedDelay(ctx);
        ChargeTriggerJobService.cancel(ctx);
        Intent i = new Intent(ctx, BatteryMonitorService.class);
        i.setAction(ACTION_STOP);
        try {
            if (serviceAlive) {
                ctx.startService(i);
            } else {
                ctx.stopService(i);
            }
        } catch (Throwable ignored) {
            try { ctx.stopService(i); } catch (Throwable ignored2) {}
        }
        isMonitoring = false;
        serviceAlive = false;
        isAlarmRinging = false;
        delayEndElapsedMs = 0L;
        notifyListenerStatic();
    }

    public static void stopAlarmOnly(Context ctx) {
        stopPreviewSound();
        stopSystemRingtoneFallback();
        vibrateExternal(ctx, false, false);
        abandonAudioFocusStatic(ctx != null ? ctx.getApplicationContext() : null);
        cancelFallbackAlertNotification(ctx);
        setPersistedAlerted(ctx, true);
        if (serviceAlive) {
            Intent i = new Intent(ctx, BatteryMonitorService.class);
            i.setAction(ACTION_STOP_ALARM);
            try { ctx.startService(i); } catch (Throwable ignored) {}
        } else {
            isAlarmRinging = false;
            notifyListenerStatic();
        }
    }

    public static void notifySettingsChanged(Context ctx) {
        if (serviceAlive) {
            Intent i = new Intent(ctx, BatteryMonitorService.class);
            i.setAction(ACTION_SETTINGS_CHANGED);
            try { ctx.startService(i); } catch (Throwable ignored) {}
        }
    }

    public static void toggleTestSound(Context ctx) {
        if (isAlarmRinging) {
            stopAlarmOnly(ctx);
            return;
        }
        if (isTestingSound) {
            stopPreviewSound();
            return;
        }
        stopPreviewSound();
        try {
            MediaPlayer mp = createConfiguredPlayer(ctx.getApplicationContext(), false, getAlarmStream(ctx));
            if (mp == null) return;
            previewPlayer = mp;
            isTestingSound = true;
            mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override public void onCompletion(MediaPlayer p) {
                    stopPreviewSound();
                }
            });
            mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override public boolean onError(MediaPlayer p, int what, int extra) {
                    stopPreviewSound();
                    return true;
                }
            });
            mp.start();
            notifyListenerStatic();
        } catch (Throwable e) {
            lastError = "Ошибка звука: " + e.getMessage();
            stopPreviewSound();
            showErrorToast(ctx, lastError);
        }
    }

    public static void stopPreviewSound() {
        isTestingSound = false;
        MediaPlayer mp = previewPlayer;
        previewPlayer = null;
        if (mp != null) {
            try { if (mp.isPlaying()) mp.stop(); } catch (Throwable ignored) {}
            try { mp.release(); } catch (Throwable ignored) {}
        }
        notifyListenerStatic();
    }

    private static File ensureCachedBuiltinAudio(Context appCtx) throws Exception {
        File out = new File(appCtx.getFilesDir(), BUILTIN_CACHE_FILENAME);
        if (out.exists() && out.length() > 1024) return out;
        File tmp = new File(appCtx.getFilesDir(), BUILTIN_CACHE_FILENAME + ".tmp");
        InputStream in = null;
        FileOutputStream fos = null;
        try {
            in = appCtx.getAssets().open(BUILTIN_AUDIO_ASSET);
            fos = new FileOutputStream(tmp);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                fos.write(buf, 0, n);
            }
            fos.flush();
        } finally {
            try { if (fos != null) fos.close(); } catch (Throwable ignored) {}
            try { if (in != null) in.close(); } catch (Throwable ignored) {}
        }
        if (out.exists()) out.delete();
        if (!tmp.renameTo(out)) {
            return tmp;
        }
        return out;
    }

    private static MediaPlayer createConfiguredPlayer(Context appCtx, boolean loop, boolean useAlarmStream) throws Exception {
        MediaPlayer mp = new MediaPlayer();
        int effectiveUsage = resolveEffectiveUsage(appCtx, useAlarmStream);
        try {
            if (Build.VERSION.SDK_INT >= 21) {
                AudioAttributes aa = new AudioAttributes.Builder()
                    .setUsage(effectiveUsage)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build();
                mp.setAudioAttributes(aa);
            }
            File customFile = new File(appCtx.getFilesDir(), CUSTOM_AUDIO_FILENAME);
            boolean loadedCustom = false;
            if (customFile.exists() && customFile.length() > 128) {
                try {
                    mp.setDataSource(customFile.getAbsolutePath());
                    loadedCustom = true;
                } catch (Throwable ignored) {
                    mp.reset();
                    if (Build.VERSION.SDK_INT >= 21) {
                        AudioAttributes aa = new AudioAttributes.Builder()
                            .setUsage(effectiveUsage)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build();
                        mp.setAudioAttributes(aa);
                    }
                }
            }
            if (!loadedCustom) {
                boolean loadedFd = false;
                try {
                    AssetFileDescriptor afd = appCtx.getAssets().openFd(BUILTIN_AUDIO_ASSET);
                    try {
                        mp.setDataSource(afd.getFileDescriptor(), afd.getStartOffset(), afd.getLength());
                        loadedFd = true;
                    } finally {
                        try { afd.close(); } catch (Throwable ignored) {}
                    }
                } catch (Throwable ignored) {}
                if (!loadedFd) {
                    mp.reset();
                    if (Build.VERSION.SDK_INT >= 21) {
                        AudioAttributes aa = new AudioAttributes.Builder()
                            .setUsage(effectiveUsage)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build();
                        mp.setAudioAttributes(aa);
                    }
                    File cached = ensureCachedBuiltinAudio(appCtx);
                    mp.setDataSource(cached.getAbsolutePath());
                }
            }
            mp.setLooping(loop);
            mp.prepare();
            return mp;
        } catch (Exception e) {
            try { mp.release(); } catch (Throwable ignored) {}
            throw e;
        }
    }

    private static void notifyListenerStatic() {
        mainHandler.post(new Runnable() {
            @Override public void run() {
                StateListener l = listener;
                if (l != null) {
                    try { l.onBatteryState(); } catch (Throwable ignored) {}
                }
            }
        });
    }

    private NotificationManager nm;
    private MediaPlayer alarmPlayer;
    private PowerManager.WakeLock alarmWakeLock;
    private PowerManager.WakeLock delayWakeLock;
    private Bitmap cachedBadge;
    private boolean receiverRegistered = false;
    private boolean alertedThisCharge = false;
    private int lastNotifiedLevel = -1;
    private boolean lastNotifiedCharging = false;
    private boolean lastNotifiedRinging = false;
    private int lastNotifiedTarget = -1;
    private int lastNotifiedDelayMin = -1;
    private Application.ActivityLifecycleCallbacks lifecycleCleanup;
    private final SharedPreferences.OnSharedPreferenceChangeListener prefListener =
        new SharedPreferences.OnSharedPreferenceChangeListener() {
            @Override
            public void onSharedPreferenceChanged(SharedPreferences sp, String key) {
                if (!isMonitoring) return;
                if (KEY_VIBRATE.equals(key) && isAlarmRinging) {
                    if (getVibrate(BatteryMonitorService.this)) {
                        startVibration(getLoopSound(BatteryMonitorService.this));
                    } else {
                        stopVibration();
                    }
                }
            }
        };

    private final Runnable delayTickRunnable = new Runnable() {
        @Override
        public void run() {
            if (!isMonitoring || delayEndElapsedMs <= 0L) {
                cancelDelayCountdown();
                return;
            }
            if (!lastCharging || lastLevel < getTargetPct(BatteryMonitorService.this)) {
                cancelDelayCountdown();
                updateNotificationIfNeeded(true);
                notifyListenerStatic();
                return;
            }
            long rem = currentDelayRemainingMs();
            if (rem <= 0L) {
                cancelDelayCountdown();
                if (!alertedThisCharge && !isAlarmRinging) {
                    setAlertedThisCharge(true);
                    startAlarmInternal();
                }
                return;
            }
            int remMin = (int) Math.max(1L, ((rem + 999L) / 1000L + 59L) / 60L);
            if (remMin != lastNotifiedDelayMin) {
                updateNotificationIfNeeded(true);
            }
            notifyListenerStatic();
            mainHandler.postDelayed(this, 1000L);
        }
    };

    private final Runnable batteryPollRunnable = new Runnable() {
        @Override
        public void run() {
            if (!serviceAlive || !isMonitoring) return;
            readSnapshotOnly(BatteryMonitorService.this);
            if (!lastCharging && isArmed(BatteryMonitorService.this)) {
                stopForegroundAndRearm();
                return;
            }
            evaluateChargeState();
            updateNotificationIfNeeded(false);
            notifyListenerStatic();
            mainHandler.postDelayed(this, BATTERY_POLL_MS);
        }
    };

    private final BroadcastReceiver batteryReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            String act = intent.getAction();
            if (Intent.ACTION_POWER_DISCONNECTED.equals(act)) {
                lastCharging = false;
                lastPlugType = "От батареи";
                setAlertedThisCharge(false);
                cancelDelayCountdown();
                if (isAlarmRinging) {
                    stopAlarmInternal();
                }
                if (isArmed(BatteryMonitorService.this)) {
                    // Auto-stop foreground notification on unplug and re-arm for next charge
                    stopForegroundAndRearm();
                } else {
                    updateNotificationIfNeeded(true);
                    notifyListenerStatic();
                }
                return;
            }
            if (Intent.ACTION_BATTERY_CHANGED.equals(act)) {
                parseBatteryIntent(intent);
                evaluateChargeState();
                updateNotificationIfNeeded(false);
                notifyListenerStatic();
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        ensureChannels();
        try { prefs(this).registerOnSharedPreferenceChangeListener(prefListener); } catch (Throwable ignored) {}
        try {
            Application app = getApplication();
            if (app != null) {
                lifecycleCleanup = new Application.ActivityLifecycleCallbacks() {
                    @Override public void onActivityCreated(Activity a, Bundle b) {}
                    @Override public void onActivityStarted(Activity a) {}
                    @Override public void onActivityResumed(Activity a) {}
                    @Override public void onActivityPaused(Activity a) {}
                    @Override public void onActivityStopped(Activity a) {}
                    @Override public void onActivitySaveInstanceState(Activity a, Bundle b) {}
                    @Override public void onActivityDestroyed(Activity a) {
                        if (a instanceof MainActivity) {
                            listener = null;
                        }
                    }
                };
                app.registerActivityLifecycleCallbacks(lifecycleCleanup);
            }
        } catch (Throwable ignored) {}
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String act = intent != null ? intent.getAction() : ACTION_START;
        if (ACTION_STOP.equals(act)) {
            stopMonitoringInternal();
            return START_NOT_STICKY;
        }
        if (ACTION_STOP_ALARM.equals(act)) {
            setAlertedThisCharge(true);
            stopAlarmInternal();
            updateNotificationIfNeeded(true);
            notifyListenerStatic();
            return START_STICKY;
        }
        if (ACTION_DELAY_EXPIRED.equals(act)) {
            readSnapshotOnly(this);
            if (isMonitoring && lastCharging && lastLevel >= getTargetPct(this) && !alertedThisCharge && !isAlarmRinging) {
                cancelDelayCountdown();
                setAlertedThisCharge(true);
                startAlarmInternal();
            } else if (!serviceAlive && isArmed(this) && lastCharging) {
                startMonitoringInternal(true, false);
            }
            return START_STICKY;
        }
        if (ACTION_KEEPALIVE_TICK.equals(act)) {
            if (!isMonitoring && !isArmed(this)) {
                cancelKeepaliveAlarm();
                return START_NOT_STICKY;
            }
            PowerManager.WakeLock tickWl = null;
            try {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    tickWl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BatteryGuard::KeepaliveTick");
                    tickWl.setReferenceCounted(false);
                    tickWl.acquire(3000L);
                }
            } catch (Throwable ignored) {}
            try {
                if (!serviceAlive && isArmed(this)) {
                    readSnapshotOnly(this);
                    if (lastCharging) {
                        startMonitoringInternal(true, false);
                    } else {
                        ChargeTriggerJobService.ensureScheduled(this);
                        cancelKeepaliveAlarm();
                    }
                    return START_STICKY;
                }
                readSnapshotOnly(this);
                if (!lastCharging && isArmed(this)) {
                    stopForegroundAndRearm();
                    return START_NOT_STICKY;
                }
                evaluateChargeState();
                updateNotificationIfNeeded(false);
                notifyListenerStatic();
                if (serviceAlive && lastCharging) {
                    scheduleKeepaliveAlarm(KEEPALIVE_INTERVAL_MS);
                }
            } finally {
                try {
                    if (tickWl != null && tickWl.isHeld()) tickWl.release();
                } catch (Throwable ignored) {}
            }
            return START_STICKY;
        }
        if (ACTION_SETTINGS_CHANGED.equals(act)) {
            if (isMonitoring) {
                int target = getTargetPct(this);
                if (lastLevel < target) {
                    setAlertedThisCharge(false);
                    cancelDelayCountdown();
                } else if (delayEndElapsedMs > 0L) {
                    cancelDelayCountdown();
                }
                evaluateChargeState();
                updateNotificationIfNeeded(true);
                notifyListenerStatic();
            }
            return START_STICKY;
        }
        boolean isSystemRestart = (intent == null);
        boolean freshUserStart = (intent != null && intent.getBooleanExtra(EXTRA_FRESH_USER_START, false));
        startMonitoringInternal(isSystemRestart, freshUserStart);
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        if (isArmed(this)) {
            readSnapshotOnly(this);
            if (lastCharging) {
                scheduleRestartAlarm(1000L);
                ChargeTriggerJobService.schedule(this, 0L);
            } else {
                ChargeTriggerJobService.ensureScheduled(this);
            }
        }
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        try { prefs(this).unregisterOnSharedPreferenceChangeListener(prefListener); } catch (Throwable ignored) {}
        mainHandler.removeCallbacks(batteryPollRunnable);
        cancelKeepaliveAlarm();
        unregisterBatteryReceiver();
        cancelDelayCountdown();
        stopAlarmInternal();
        serviceAlive = false;
        isMonitoring = isArmed(this);
        try {
            Application app = getApplication();
            if (app != null && lifecycleCleanup != null) {
                app.unregisterActivityLifecycleCallbacks(lifecycleCleanup);
            }
        } catch (Throwable ignored) {}
        lifecycleCleanup = null;
        notifyListenerStatic();
        super.onDestroy();
    }

    private void setAlertedThisCharge(boolean val) {
        alertedThisCharge = val;
        try { prefs(this).edit().putBoolean(KEY_ALERTED_CYCLE, val).apply(); } catch (Throwable ignored) {}
    }

    private void startMonitoringInternal(boolean isSystemRestart, boolean freshUserStart) {
        stopPreviewSound();
        mainHandler.removeCallbacks(batteryPollRunnable);
        try {
            IntentFilter f = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
            Intent bi = getApplicationContext().registerReceiver(null, f);
            if (bi != null) parseBatteryIntent(bi);
        } catch (Throwable ignored) {}
        serviceAlive = true;
        isMonitoring = true;
        if (freshUserStart) {
            setAlertedThisCharge(false);
            cancelDelayCountdown();
        } else {
            alertedThisCharge = getPersistedAlerted(this);
        }

        if (!receiverRegistered) {
            IntentFilter f = new IntentFilter();
            f.addAction(Intent.ACTION_BATTERY_CHANGED);
            f.addAction(Intent.ACTION_POWER_DISCONNECTED);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(batteryReceiver, f, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(batteryReceiver, f);
            }
            receiverRegistered = true;
        }

        Notification notif = buildNotification();
        boolean fgOk = false;
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIFICATION_ID, notif);
            }
            fgOk = true;
        } catch (Throwable e) {
            lastError = "Не удалось запустить уведомление: " + e.getClass().getSimpleName();
        }
        if (!fgOk) {
            mainHandler.removeCallbacks(batteryPollRunnable);
            unregisterBatteryReceiver();
            cancelDelayCountdown();
            stopAlarmInternal();
            serviceAlive = false;
            if (!ChargeTriggerJobService.isFallbackRunning()) {
                setArmed(this, false);
                ChargeTriggerJobService.cancel(this);
                isMonitoring = false;
            } else {
                isMonitoring = true;
            }
            notifyListenerStatic();
            showErrorToast(this, lastError);
            stopSelf();
            return;
        }
        if (!lastCharging && isArmed(this)) {
            stopForegroundAndRearm();
            return;
        }
        recordNotifSnapshot();
        mainHandler.postDelayed(batteryPollRunnable, BATTERY_POLL_MS);
        scheduleKeepaliveAlarm(KEEPALIVE_INTERVAL_MS);
        if (!freshUserStart && !alertedThisCharge && lastCharging && lastLevel >= getTargetPct(this)) {
            long restoredEnd = restorePersistedDelayEnd(this);
            if (restoredEnd == 1L) {
                cancelDelayCountdown();
                setAlertedThisCharge(true);
                startAlarmInternal();
                return;
            } else if (restoredEnd > 1L) {
                long rem = restoredEnd - android.os.SystemClock.elapsedRealtime();
                if (rem > 1000L) {
                    startDelayCountdownMs(rem);
                    notifyListenerStatic();
                    return;
                }
            }
        }
        evaluateChargeState();
        notifyListenerStatic();
    }

    private void stopForegroundAndRearm() {
        mainHandler.removeCallbacks(batteryPollRunnable);
        cancelKeepaliveAlarm();
        unregisterBatteryReceiver();
        cancelDelayCountdown();
        stopAlarmInternal();
        serviceAlive = false;
        isMonitoring = true;
        setAlertedThisCharge(false);
        try {
            if (Build.VERSION.SDK_INT >= 24) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (Throwable ignored) {}
        if (nm != null) nm.cancel(NOTIFICATION_ID);
        ChargeTriggerJobService.schedule(this, 2000L);
        notifyListenerStatic();
        stopSelf();
    }

    private void stopMonitoringInternal() {
        mainHandler.removeCallbacks(batteryPollRunnable);
        cancelKeepaliveAlarm();
        unregisterBatteryReceiver();
        cancelDelayCountdown();
        stopAlarmInternal();
        setArmed(this, false);
        ChargeTriggerJobService.cancel(this);
        serviceAlive = false;
        isMonitoring = false;
        setAlertedThisCharge(false);
        try {
            if (Build.VERSION.SDK_INT >= 24) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (Throwable ignored) {}
        if (nm != null) nm.cancel(NOTIFICATION_ID);
        notifyListenerStatic();
        stopSelf();
    }

    private void unregisterBatteryReceiver() {
        if (receiverRegistered) {
            try { unregisterReceiver(batteryReceiver); } catch (Throwable ignored) {}
            receiverRegistered = false;
        }
    }

    private void evaluateChargeState() {
        if (!isMonitoring) return;
        int target = getTargetPct(this);
        if (!lastCharging) {
            setAlertedThisCharge(false);
            cancelDelayCountdown();
            if (isAlarmRinging) {
                stopAlarmInternal();
            }
            return;
        }
        if (lastLevel >= 0 && lastLevel < target - 1) {
            setAlertedThisCharge(false);
            cancelDelayCountdown();
        }
        if (lastLevel >= target && !alertedThisCharge && !isAlarmRinging) {
            int delayMin = getDelayMin(this);
            if (delayMin <= 0) {
                cancelDelayCountdown();
                setAlertedThisCharge(true);
                startAlarmInternal();
            } else if (delayEndElapsedMs <= 0L) {
                startDelayCountdown(delayMin);
            }
        }
    }

    private void startDelayCountdown(int delayMin) {
        startDelayCountdownMs(delayMin * 60000L);
    }

    private PendingIntent getDelayExpiredPendingIntent() {
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) piFlags |= PendingIntent.FLAG_IMMUTABLE;
        Intent i = new Intent(this, BatteryMonitorService.class);
        i.setAction(ACTION_DELAY_EXPIRED);
        return PendingIntent.getService(this, DELAY_ALARM_REQ_CODE, i, piFlags);
    }

    private void scheduleExactOrIdleWakeup(AlarmManager am, long triggerAtElapsedMs, PendingIntent pi) {
        if (am == null || pi == null) return;
        if (Build.VERSION.SDK_INT >= 31) {
            boolean canExact = false;
            try { canExact = am.canScheduleExactAlarms(); } catch (Throwable ignored) {}
            if (canExact) {
                try {
                    am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtElapsedMs, pi);
                    return;
                } catch (Throwable ignored) {}
            }
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtElapsedMs, pi);
        } else if (Build.VERSION.SDK_INT >= 23) {
            try {
                am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtElapsedMs, pi);
            } catch (Throwable ignored) {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtElapsedMs, pi);
            }
        } else if (Build.VERSION.SDK_INT >= 19) {
            am.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtElapsedMs, pi);
        } else {
            am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtElapsedMs, pi);
        }
    }

    private PendingIntent getKeepalivePendingIntent() {
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) piFlags |= PendingIntent.FLAG_IMMUTABLE;
        Intent i = new Intent(this, BatteryMonitorService.class);
        i.setAction(ACTION_KEEPALIVE_TICK);
        if (Build.VERSION.SDK_INT >= 26) {
            return PendingIntent.getForegroundService(this, KEEPALIVE_ALARM_REQ_CODE, i, piFlags);
        }
        return PendingIntent.getService(this, KEEPALIVE_ALARM_REQ_CODE, i, piFlags);
    }

    private void scheduleKeepaliveAlarm(long delayMs) {
        try {
            AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            long triggerAt = android.os.SystemClock.elapsedRealtime() + delayMs;
            scheduleExactOrIdleWakeup(am, triggerAt, getKeepalivePendingIntent());
        } catch (Throwable ignored) {}
    }

    private void cancelKeepaliveAlarm() {
        try {
            AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
            if (am != null) am.cancel(getKeepalivePendingIntent());
        } catch (Throwable ignored) {}
    }

    private void scheduleRestartAlarm(long delayMs) {
        try {
            AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) piFlags |= PendingIntent.FLAG_IMMUTABLE;
            Intent i = new Intent(this, BatteryMonitorService.class);
            i.setAction(ACTION_START);
            PendingIntent pi = Build.VERSION.SDK_INT >= 26
                ? PendingIntent.getForegroundService(this, DELAY_ALARM_REQ_CODE + 2, i, piFlags)
                : PendingIntent.getService(this, DELAY_ALARM_REQ_CODE + 2, i, piFlags);
            scheduleExactOrIdleWakeup(am, android.os.SystemClock.elapsedRealtime() + delayMs, pi);
        } catch (Throwable ignored) {}
    }

    private void scheduleDelayWakeupAlarm(long triggerAtElapsedMs) {
        try {
            AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            scheduleExactOrIdleWakeup(am, triggerAtElapsedMs, getDelayExpiredPendingIntent());
        } catch (Throwable ignored) {}
    }

    private void cancelDelayWakeupAlarm() {
        try {
            AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
            if (am != null) am.cancel(getDelayExpiredPendingIntent());
        } catch (Throwable ignored) {}
    }

    private void startDelayCountdownMs(long durMs) {
        cancelDelayCountdown();
        long nowElapsed = android.os.SystemClock.elapsedRealtime();
        delayEndElapsedMs = nowElapsed + durMs;
        savePersistedDelay(this, delayEndElapsedMs);
        scheduleDelayWakeupAlarm(delayEndElapsedMs);
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                delayWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BatteryGuard::DelayCountdown");
                delayWakeLock.setReferenceCounted(false);
                delayWakeLock.acquire(durMs + 15000L);
            }
        } catch (Throwable ignored) {}
        updateNotificationIfNeeded(true);
        notifyListenerStatic();
        mainHandler.postDelayed(delayTickRunnable, 1000L);
    }

    private void cancelDelayCountdown() {
        mainHandler.removeCallbacks(delayTickRunnable);
        cancelDelayWakeupAlarm();
        delayEndElapsedMs = 0L;
        lastNotifiedDelayMin = -1;
        clearPersistedDelay(this);
        try {
            if (delayWakeLock != null && delayWakeLock.isHeld()) {
                delayWakeLock.release();
            }
        } catch (Throwable ignored) {
        } finally {
            delayWakeLock = null;
        }
    }

    private final Runnable repeatAlarmRunnable = new Runnable() {
        @Override
        public void run() {
            if (!isMonitoring || !isAlarmRinging || !lastCharging) {
                stopAlarmInternal();
                updateNotificationIfNeeded(true);
                notifyListenerStatic();
                return;
            }
            playAlarmOnce();
        }
    };

    private void playAlarmOnce() {
        stopAlarmPlayerOnly();
        stopSystemRingtoneFallback();
        acquireAlarmWakeLock();
        boolean useAlarm = getAlarmStream(this);
        requestAudioFocusStatic(getApplicationContext(), useAlarm);
        try {
            MediaPlayer mp = createConfiguredPlayer(getApplicationContext(), false, useAlarm);
            if (mp != null) {
                alarmPlayer = mp;
                mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                    @Override public void onCompletion(MediaPlayer p) {
                        stopAlarmPlayerOnly();
                        if (isAlarmRinging && isMonitoring && lastCharging && getLoopSound(BatteryMonitorService.this)) {
                            mainHandler.postDelayed(repeatAlarmRunnable, 1600L);
                        } else {
                            stopAlarmInternal();
                            updateNotificationIfNeeded(true);
                            notifyListenerStatic();
                        }
                    }
                });
                mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                    @Override public boolean onError(MediaPlayer p, int what, int extra) {
                        lastError = "Ошибка воспроизведения сигнала (" + what + ")";
                        stopAlarmPlayerOnly();
                        if (!playSystemRingtoneFallback(getApplicationContext())) {
                            stopAlarmInternal();
                            updateNotificationIfNeeded(true);
                            notifyListenerStatic();
                            showErrorToast(BatteryMonitorService.this, lastError);
                        }
                        return true;
                    }
                });
                mp.start();
            }
        } catch (Throwable e) {
            lastError = "Ошибка сигнала: " + e.getMessage();
            if (!playSystemRingtoneFallback(getApplicationContext())) {
                stopAlarmInternal();
                updateNotificationIfNeeded(true);
                notifyListenerStatic();
                showErrorToast(this, lastError);
            }
        }
    }

    private void startAlarmInternal() {
        stopPreviewSound();
        mainHandler.removeCallbacks(repeatAlarmRunnable);
        stopAlarmPlayerOnly();
        acquireAlarmWakeLock();
        isAlarmRinging = true;

        playAlarmOnce();

        if (isAlarmRinging && getVibrate(this)) {
            startVibration(getLoopSound(this));
        }
        updateNotificationIfNeeded(true);
        notifyListenerStatic();
    }

    private void stopAlarmInternal() {
        isAlarmRinging = false;
        mainHandler.removeCallbacks(repeatAlarmRunnable);
        stopAlarmPlayerOnly();
        stopSystemRingtoneFallback();
        stopVibration();
        abandonAudioFocusStatic(getApplicationContext());
        releaseAlarmWakeLock();
    }

    private void stopAlarmPlayerOnly() {
        MediaPlayer mp = alarmPlayer;
        alarmPlayer = null;
        if (mp != null) {
            try { if (mp.isPlaying()) mp.stop(); } catch (Throwable ignored) {}
            try { mp.release(); } catch (Throwable ignored) {}
        }
    }

    @SuppressWarnings("deprecation")
    private void startVibration(boolean loop) {
        try {
            Vibrator vib = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
            if (vib == null || !vib.hasVibrator()) return;
            long[] pattern = new long[]{0, 450, 350, 450, 900};
            int repeat = loop ? 0 : -1;
            if (Build.VERSION.SDK_INT >= 26) {
                vib.vibrate(VibrationEffect.createWaveform(pattern, repeat));
            } else {
                vib.vibrate(pattern, repeat);
            }
        } catch (Throwable ignored) {}
    }

    private void stopVibration() {
        try {
            Vibrator vib = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
            if (vib != null) vib.cancel();
        } catch (Throwable ignored) {}
    }

    private void acquireAlarmWakeLock() {
        releaseAlarmWakeLock();
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                alarmWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BatteryGuard::FullAlarm");
                alarmWakeLock.setReferenceCounted(false);
                alarmWakeLock.acquire(5 * 60 * 1000L);
            }
        } catch (Throwable ignored) {}
    }

    private void releaseAlarmWakeLock() {
        try {
            if (alarmWakeLock != null && alarmWakeLock.isHeld()) {
                alarmWakeLock.release();
            }
        } catch (Throwable ignored) {
        } finally {
            alarmWakeLock = null;
        }
    }

    private void ensureChannels() {
        if (Build.VERSION.SDK_INT >= 26 && nm != null) {
            NotificationChannel chMon = new NotificationChannel(
                CHANNEL_MONITOR,
                "Мониторинг заряда",
                NotificationManager.IMPORTANCE_DEFAULT
            );
            chMon.setDescription("Постоянный статус зарядки и Live Updates");
            chMon.setSound(null, null);
            chMon.enableVibration(false);
            chMon.enableLights(false);
            chMon.setShowBadge(false);
            chMon.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
            nm.createNotificationChannel(chMon);

            NotificationChannel chAlert = new NotificationChannel(
                CHANNEL_ALERT,
                "Сигнал полного заряда",
                NotificationManager.IMPORTANCE_HIGH
            );
            chAlert.setDescription("Уведомление при достижении заданного процента");
            chAlert.setSound(null, null);
            chAlert.enableVibration(false);
            chAlert.setShowBadge(false);
            chAlert.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
            nm.createNotificationChannel(chAlert);
        }
    }

    private void recordNotifSnapshot() {
        lastNotifiedLevel = lastLevel;
        lastNotifiedCharging = lastCharging;
        lastNotifiedRinging = isAlarmRinging;
        lastNotifiedTarget = getTargetPct(this);
        long dRem = currentDelayRemainingMs();
        lastNotifiedDelayMin = dRem > 0L ? (int) Math.max(1L, ((dRem + 999L) / 1000L + 59L) / 60L) : -1;
    }

    private void updateNotificationIfNeeded(boolean force) {
        if (!isMonitoring || nm == null) return;
        int curTarget = getTargetPct(this);
        long dRem = currentDelayRemainingMs();
        int curDelayMin = dRem > 0L ? (int) Math.max(1L, ((dRem + 999L) / 1000L + 59L) / 60L) : -1;
        if (!force &&
            lastLevel == lastNotifiedLevel &&
            lastCharging == lastNotifiedCharging &&
            isAlarmRinging == lastNotifiedRinging &&
            curTarget == lastNotifiedTarget &&
            curDelayMin == lastNotifiedDelayMin) {
            return;
        }
        recordNotifSnapshot();
        try {
            nm.notify(NOTIFICATION_ID, buildNotification());
        } catch (Throwable ignored) {}
    }

    private Bitmap getCapsuleBadgeBitmap() {
        if (cachedBadge != null && !cachedBadge.isRecycled()) {
            return cachedBadge;
        }
        try {
            int size = 144;
            Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bmp);
            Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
            bg.setColor(0xFF1C1C20);
            c.drawCircle(size / 2f, size / 2f, size / 2f, bg);

            Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
            ring.setStyle(Paint.Style.STROKE);
            ring.setStrokeWidth(3f);
            ring.setColor(0x2EFFFFFF);
            c.drawCircle(size / 2f, size / 2f, size / 2f - 1.5f, ring);

            Drawable dr = getDrawable(R.drawable.ic_battery_guard);
            if (dr != null) {
                dr = dr.mutate();
                dr.setTint(0xFFF2F2F7);
                int pad = (int) (size * 0.28f);
                dr.setBounds(pad, pad, size - pad, size - pad);
                dr.draw(c);
            }
            cachedBadge = bmp;
            return bmp;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private Notification buildNotification() {
        int pct = lastLevel >= 0 ? lastLevel : 0;
        int target = getTargetPct(this);
        String chipText = pct + "%";
        String title;
        String subtitle;

        long dRemMs = currentDelayRemainingMs();
        int dRemMin = dRemMs > 0L ? (int) Math.max(1L, ((dRemMs + 999L) / 1000L + 59L) / 60L) : 0;

        if (isAlarmRinging) {
            title = "Заряд " + pct + "% · Пора отключить";
            subtitle = "Достигнут порог " + target + "% · отключите кабель";
        } else if (dRemMs > 0L && lastCharging) {
            title = "Заряд " + pct + "% · дозарядка";
            subtitle = "Сигнал через " + dRemMin + " мин · цель " + target + "%";
        } else if (lastCharging) {
            title = "Заряд " + pct + "% · цель " + target + "%";
            String tempStr = lastTempC > 0f ? String.format(java.util.Locale.US, " · %.1f°C", lastTempC) : "";
            subtitle = lastPlugType + tempStr;
        } else {
            title = "Заряд " + pct + "% · ожидание";
            subtitle = "Подключите зарядку (сигнал на " + target + "%)";
        }

        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) piFlags |= PendingIntent.FLAG_IMMUTABLE;

        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openPi = PendingIntent.getActivity(this, 0, openIntent, piFlags);

        Intent stopAlarmIntent = new Intent(this, BatteryMonitorService.class);
        stopAlarmIntent.setAction(ACTION_STOP_ALARM);
        PendingIntent stopAlarmPi = PendingIntent.getService(this, 1, stopAlarmIntent, piFlags);

        Intent stopMonIntent = new Intent(this, BatteryMonitorService.class);
        stopMonIntent.setAction(ACTION_STOP);
        PendingIntent stopMonPi = PendingIntent.getService(this, 2, stopMonIntent, piFlags);

        String chId = isAlarmRinging ? CHANNEL_ALERT : CHANNEL_MONITOR;
        Notification.Builder b = (Build.VERSION.SDK_INT >= 26)
            ? new Notification.Builder(this, chId)
            : new Notification.Builder(this);

        b.setSmallIcon(R.drawable.ic_battery_guard)
         .setColor(CAPSULE_ACCENT_COLOR)
         .setContentTitle(title)
         .setContentText(subtitle)
         .setOngoing(true)
         .setOnlyAlertOnce(!isAlarmRinging)
         .setCategory(isAlarmRinging ? Notification.CATEGORY_ALARM : Notification.CATEGORY_STATUS)
         .setVisibility(Notification.VISIBILITY_PUBLIC)
         .setContentIntent(openPi);

        if (dRemMs > 0L && lastCharging && !isAlarmRinging) {
            b.setWhen(System.currentTimeMillis() + dRemMs)
             .setShowWhen(true)
             .setUsesChronometer(true);
            if (Build.VERSION.SDK_INT >= 24) {
                b.setChronometerCountDown(true);
            }
        }

        Bitmap badge = getCapsuleBadgeBitmap();
        if (badge != null) {
            b.setLargeIcon(badge);
        }

        if (Build.VERSION.SDK_INT >= 23) {
            if (isAlarmRinging) {
                b.addAction(new Notification.Action.Builder(
                    Icon.createWithResource(this, android.R.drawable.ic_lock_silent_mode),
                    "Стоп звук",
                    stopAlarmPi
                ).build());
            }
            b.addAction(new Notification.Action.Builder(
                Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
                "Выкл",
                stopMonPi
            ).build());
        }

        // Android 16+ (API 36) Live Updates via Reflection
        if (Build.VERSION.SDK_INT >= 36) {
            try {
                Method mProm = Notification.Builder.class.getMethod("setRequestPromotedOngoing", boolean.class);
                mProm.invoke(b, true);
            } catch (Throwable ignored) {}
            try {
                Method mShort = Notification.Builder.class.getMethod("setShortCriticalText", CharSequence.class);
                mShort.invoke(b, chipText);
            } catch (Throwable ignored) {}
        }

        // Xiaomi HyperOS (HyperIsland) extras
        Bundle extras = new Bundle();
        String miuiJson = "{\"param_v2\":{\"business\":\"battery_guard\","
            + "\"ticker\":\"Заряд: " + chipText + "\","
            + "\"enableFloat\":" + (isAlarmRinging ? "true" : "false") + ",\"updatable\":true,\"islandFirstFloat\":false,"
            + "\"aodTitle\":\"" + chipText + "\","
            + "\"baseInfo\":{\"type\":1,\"title\":\"" + title.replace("\"", "") + "\","
            + "\"content\":\"" + subtitle.replace("\"", "") + "\"}}}";
        extras.putString("miui.focus.param", miuiJson);
        b.addExtras(extras);

        Notification notif = b.build();
        if (Build.VERSION.SDK_INT >= 36) {
            notif.flags = notif.flags | FLAG_PROMOTED_ONGOING;
        }
        return notif;
    }
}
