package com.ferhad.batteryguard;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.MediaPlayer;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;

/**
 * Auto-start trigger when charger is plugged in (Android 8-16 compliant via JobScheduler).
 * - Armed via setRequiresCharging(true) with zero persistent notification while off charger.
 * - On charger plug-in: requests BatteryMonitorService foreground service and waits up to 1.5s
 *   to confirm serviceAlive == true before finishing the job.
 * - If startForeground() fails or is denied by OEM battery restrictions, stays alive in-job,
 *   persists the delay deadline in SharedPreferences across JobScheduler restarts, holds a
 *   PARTIAL_WAKE_LOCK during delay/alarm, polls BatteryManager every 15s, and plays the full
 *   configured alarm + vibration + notification.
 */
public class ChargeTriggerJobService extends JobService {

    public static final int JOB_ID = 4091;
    private static final long FALLBACK_POLL_MS = 15000L;
    private static volatile boolean sFallbackRunning = false;

    public static boolean isFallbackRunning() {
        return sFallbackRunning;
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean receiverRegistered = false;
    private boolean alertedInFallback = false;
    private long fallbackDelayEndElapsed = 0L;
    private PowerManager.WakeLock fallbackWakeLock = null;
    private JobParameters activeParams = null;

    public static boolean schedule(Context ctx, long minLatencyMs) {
        if (ctx == null || Build.VERSION.SDK_INT < 21) return false;
        try {
            Context appCtx = ctx.getApplicationContext();
            JobScheduler js = (JobScheduler) appCtx.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js == null) {
                BatteryMonitorService.lastError = "JobScheduler недоступен";
                return false;
            }
            JobInfo.Builder b = new JobInfo.Builder(
                JOB_ID,
                new ComponentName(appCtx, ChargeTriggerJobService.class)
            ).setRequiresCharging(true)
             .setPersisted(true);
            if (minLatencyMs > 0L) {
                b.setMinimumLatency(minLatencyMs);
            }
            int res = js.schedule(b.build());
            if (res != JobScheduler.RESULT_SUCCESS) {
                BatteryMonitorService.lastError = "Не удалось запланировать автостарт (код " + res + ")";
                return false;
            }
            return true;
        } catch (Throwable e) {
            BatteryMonitorService.lastError = "Ошибка автостарта: " + e.getClass().getSimpleName();
            return false;
        }
    }

    public static void ensureScheduled(Context ctx) {
        if (ctx == null || Build.VERSION.SDK_INT < 21) return;
        try {
            Context appCtx = ctx.getApplicationContext();
            JobScheduler js = (JobScheduler) appCtx.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js == null) return;
            if (Build.VERSION.SDK_INT >= 24) {
                if (js.getPendingJob(JOB_ID) != null) return;
            }
            schedule(appCtx, 0L);
        } catch (Throwable ignored) {}
    }

    public static void cancel(Context ctx) {
        if (ctx == null || Build.VERSION.SDK_INT < 21) return;
        try {
            JobScheduler js = (JobScheduler) ctx.getApplicationContext().getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js != null) js.cancel(JOB_ID);
        } catch (Throwable ignored) {}
    }

    private void acquireFallbackWakeLock(long timeoutMs) {
        releaseFallbackWakeLock();
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                fallbackWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BatteryGuard::FallbackMonitor");
                fallbackWakeLock.setReferenceCounted(false);
                fallbackWakeLock.acquire(timeoutMs);
            }
        } catch (Throwable ignored) {}
    }

    private void releaseFallbackWakeLock() {
        try {
            if (fallbackWakeLock != null && fallbackWakeLock.isHeld()) {
                fallbackWakeLock.release();
            }
        } catch (Throwable ignored) {
        } finally {
            fallbackWakeLock = null;
        }
    }

    private final Runnable verifyHandoffRunnable = new Runnable() {
        @Override
        public void run() {
            if (BatteryMonitorService.serviceAlive) {
                finishJobCleanly(false, false);
                return;
            }
            if (!BatteryMonitorService.isArmed(ChargeTriggerJobService.this)) {
                finishJobCleanly(false, true);
                return;
            }
            BatteryMonitorService.readSnapshotOnly(ChargeTriggerJobService.this);
            if (!BatteryMonitorService.lastCharging) {
                finishJobCleanly(true, true);
                return;
            }
            enterFallbackMonitor();
        }
    };

    private final Runnable fallbackPollRunnable = new Runnable() {
        @Override
        public void run() {
            if (!sFallbackRunning) return;
            evaluateFallback();
            if (sFallbackRunning) {
                handler.postDelayed(this, FALLBACK_POLL_MS);
            }
        }
    };

    private final Runnable fallbackDelayTick = new Runnable() {
        @Override
        public void run() {
            if (!sFallbackRunning || fallbackDelayEndElapsed <= 0L) return;
            BatteryMonitorService.readSnapshotOnly(ChargeTriggerJobService.this);
            if (!BatteryMonitorService.lastCharging) {
                finishJobCleanly(BatteryMonitorService.isArmed(ChargeTriggerJobService.this), true);
                return;
            }
            if (BatteryMonitorService.lastLevel < BatteryMonitorService.getTargetPct(ChargeTriggerJobService.this)) {
                fallbackDelayEndElapsed = 0L;
                BatteryMonitorService.delayEndElapsedMs = 0L;
                BatteryMonitorService.clearPersistedDelay(ChargeTriggerJobService.this);
                releaseFallbackWakeLock();
                return;
            }
            long rem = fallbackDelayEndElapsed - SystemClock.elapsedRealtime();
            if (rem <= 0L) {
                fallbackDelayEndElapsed = 0L;
                BatteryMonitorService.delayEndElapsedMs = 0L;
                BatteryMonitorService.clearPersistedDelay(ChargeTriggerJobService.this);
                if (!alertedInFallback) {
                    alertedInFallback = true;
                    BatteryMonitorService.setPersistedAlerted(ChargeTriggerJobService.this, true);
                    startFallbackAlarmCycle();
                }
                return;
            }
            handler.postDelayed(this, 1000L);
        }
    };

    private final Runnable fallbackRepeatRunnable = new Runnable() {
        @Override
        public void run() {
            if (!sFallbackRunning || !BatteryMonitorService.isAlarmRinging || !BatteryMonitorService.lastCharging) {
                BatteryMonitorService.stopFallbackAlarmExternal(ChargeTriggerJobService.this);
                releaseFallbackWakeLock();
                return;
            }
            playFallbackOnce();
        }
    };

    private final BroadcastReceiver fallbackReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            if (Intent.ACTION_POWER_DISCONNECTED.equals(intent.getAction())) {
                finishJobCleanly(BatteryMonitorService.isArmed(ChargeTriggerJobService.this), true);
                return;
            }
            if (Intent.ACTION_BATTERY_CHANGED.equals(intent.getAction())) {
                evaluateFallback();
            }
        }
    };

    @Override
    public boolean onStartJob(JobParameters params) {
        if (!BatteryMonitorService.isArmed(this)) {
            return false;
        }
        BatteryMonitorService.readSnapshotOnly(this);
        if (!BatteryMonitorService.lastCharging) {
            BatteryMonitorService.setPersistedAlerted(this, false);
            BatteryMonitorService.clearPersistedDelay(this);
            schedule(this, 2000L);
            return false;
        }
        if (BatteryMonitorService.serviceAlive) {
            return false;
        }

        activeParams = params;
        sFallbackRunning = true;
        acquireFallbackWakeLock(30000L);
        boolean reqAccepted = BatteryMonitorService.startForegroundFromTrigger(this);
        if (reqAccepted) {
            handler.postDelayed(verifyHandoffRunnable, 1500L);
        } else {
            enterFallbackMonitor();
        }
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        // Keep persisted delay/alerted intact if still charging so rescheduled job resumes without resetting!
        BatteryMonitorService.readSnapshotOnly(this);
        boolean unplugged = !BatteryMonitorService.lastCharging;
        stopFallbackInternal(unplugged);
        activeParams = null;
        if (BatteryMonitorService.isArmed(this) && !BatteryMonitorService.serviceAlive) {
            schedule(this, unplugged ? 2000L : 0L);
        }
        return false;
    }

    private void enterFallbackMonitor() {
        if (!sFallbackRunning) return;
        acquireFallbackWakeLock(15 * 60 * 1000L);
        alertedInFallback = BatteryMonitorService.getPersistedAlerted(this);
        fallbackDelayEndElapsed = 0L;
        if (!receiverRegistered) {
            IntentFilter f = new IntentFilter();
            f.addAction(Intent.ACTION_BATTERY_CHANGED);
            f.addAction(Intent.ACTION_POWER_DISCONNECTED);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(fallbackReceiver, f, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(fallbackReceiver, f);
            }
            receiverRegistered = true;
        }
        handler.removeCallbacks(fallbackPollRunnable);
        handler.postDelayed(fallbackPollRunnable, FALLBACK_POLL_MS);
        evaluateFallback();
    }

    private void evaluateFallback() {
        if (!sFallbackRunning) return;
        if (BatteryMonitorService.serviceAlive) {
            finishJobCleanly(false, false);
            return;
        }
        BatteryMonitorService.readSnapshotOnly(this);
        int target = BatteryMonitorService.getTargetPct(this);
        if (!BatteryMonitorService.lastCharging) {
            finishJobCleanly(BatteryMonitorService.isArmed(this), true);
            return;
        }
        acquireFallbackWakeLock(15 * 60 * 1000L);
        if (BatteryMonitorService.lastLevel < target - 1) {
            alertedInFallback = false;
            BatteryMonitorService.setPersistedAlerted(this, false);
            fallbackDelayEndElapsed = 0L;
            BatteryMonitorService.delayEndElapsedMs = 0L;
            BatteryMonitorService.clearPersistedDelay(this);
            handler.removeCallbacks(fallbackDelayTick);
            return;
        }
        if (BatteryMonitorService.lastLevel >= target && !alertedInFallback && !BatteryMonitorService.isAlarmRinging) {
            int delayMin = BatteryMonitorService.getDelayMin(this);
            if (delayMin <= 0) {
                alertedInFallback = true;
                BatteryMonitorService.setPersistedAlerted(this, true);
                BatteryMonitorService.clearPersistedDelay(this);
                startFallbackAlarmCycle();
                return;
            }
            if (fallbackDelayEndElapsed <= 0L) {
                long restored = BatteryMonitorService.restorePersistedDelayEnd(this);
                if (restored == 1L) {
                    // Delay already finished across a JobScheduler restart -> ring immediately!
                    alertedInFallback = true;
                    BatteryMonitorService.setPersistedAlerted(this, true);
                    BatteryMonitorService.clearPersistedDelay(this);
                    startFallbackAlarmCycle();
                    return;
                } else if (restored > 1L) {
                    fallbackDelayEndElapsed = restored;
                } else {
                    fallbackDelayEndElapsed = SystemClock.elapsedRealtime() + delayMin * 60000L;
                    BatteryMonitorService.savePersistedDelay(this, fallbackDelayEndElapsed);
                }
                BatteryMonitorService.delayEndElapsedMs = fallbackDelayEndElapsed;
                long rem = Math.max(5000L, fallbackDelayEndElapsed - SystemClock.elapsedRealtime());
                acquireFallbackWakeLock(rem + 15000L);
                handler.removeCallbacks(fallbackDelayTick);
                handler.postDelayed(fallbackDelayTick, 1000L);
            }
        }
    }

    private void startFallbackAlarmCycle() {
        acquireFallbackWakeLock(5 * 60 * 1000L);
        BatteryMonitorService.postFallbackAlertNotification(this);
        if (BatteryMonitorService.getVibrate(this)) {
            BatteryMonitorService.vibrateExternal(this, true, BatteryMonitorService.getLoopSound(this));
        }
        playFallbackOnce();
    }

    private void playFallbackOnce() {
        acquireFallbackWakeLock(5 * 60 * 1000L);
        BatteryMonitorService.playSoundOnceExternal(
            this,
            new MediaPlayer.OnCompletionListener() {
                @Override public void onCompletion(MediaPlayer mp) {
                    BatteryMonitorService.stopPreviewSound();
                    if (sFallbackRunning && BatteryMonitorService.lastCharging && BatteryMonitorService.getLoopSound(ChargeTriggerJobService.this)) {
                        BatteryMonitorService.isAlarmRinging = true;
                        handler.postDelayed(fallbackRepeatRunnable, 1600L);
                    } else {
                        BatteryMonitorService.stopFallbackAlarmExternal(ChargeTriggerJobService.this);
                        releaseFallbackWakeLock();
                    }
                }
            },
            new MediaPlayer.OnErrorListener() {
                @Override public boolean onError(MediaPlayer mp, int what, int extra) {
                    BatteryMonitorService.stopFallbackAlarmExternal(ChargeTriggerJobService.this);
                    releaseFallbackWakeLock();
                    return true;
                }
            }
        );
    }

    private void stopFallbackInternal(boolean clearCycleState) {
        sFallbackRunning = false;
        alertedInFallback = false;
        fallbackDelayEndElapsed = 0L;
        handler.removeCallbacksAndMessages(null);
        releaseFallbackWakeLock();
        if (receiverRegistered) {
            try { unregisterReceiver(fallbackReceiver); } catch (Throwable ignored) {}
            receiverRegistered = false;
        }
        if (clearCycleState) {
            BatteryMonitorService.setPersistedAlerted(this, false);
            BatteryMonitorService.clearPersistedDelay(this);
        }
        if (!BatteryMonitorService.serviceAlive) {
            BatteryMonitorService.delayEndElapsedMs = 0L;
            BatteryMonitorService.stopFallbackAlarmExternal(this);
        }
    }

    private void finishJobCleanly(boolean rearm, boolean clearCycleState) {
        JobParameters p = activeParams;
        activeParams = null;
        stopFallbackInternal(clearCycleState);
        if (rearm && !BatteryMonitorService.serviceAlive) {
            schedule(this, 2000L);
        }
        if (p != null) {
            try { jobFinished(p, false); } catch (Throwable ignored) {}
        }
    }
}
