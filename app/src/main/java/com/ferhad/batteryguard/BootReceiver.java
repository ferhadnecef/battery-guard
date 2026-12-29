package com.ferhad.batteryguard;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Re-arms ChargeTriggerJobService after device reboot or app update, and
 * immediately starts BatteryMonitorService if already plugged in.
 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || !BatteryMonitorService.isArmed(context)) return;
        BatteryMonitorService.readSnapshotOnly(context);
        if (BatteryMonitorService.lastCharging) {
            if (!BatteryMonitorService.serviceAlive && !BatteryMonitorService.startForegroundFromTrigger(context)) {
                ChargeTriggerJobService.schedule(context, 0L);
            }
        } else {
            ChargeTriggerJobService.ensureScheduled(context);
        }
    }
}
