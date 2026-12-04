/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.platform.internal.health.ccprovider;

import static lineageos.health.HealthInterface.MODE_AUTO;
import static lineageos.health.HealthInterface.MODE_LIMIT;
import static lineageos.health.HealthInterface.MODE_MANUAL;

import android.app.AlarmManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.BatteryStatsManager;
import android.os.BatteryUsageStats;
import android.os.ServiceManager;
import android.util.Log;

import org.lineageos.platform.internal.R;

import vendor.lineage.health.ChargingControlSupportedMode;
import vendor.lineage.health.ChargingLimitInfo;
import vendor.lineage.health.IChargingControl;

import java.io.IOException;
import java.io.PrintWriter;

public class Limit extends ChargingControlProvider {
    private static final int HOLD_LEVEL = 80;
    private static final long INITIAL_RETRY_MS = 60_000;
    private static final long MAX_RETRY_MS = 15 * 60_000;

    protected final int mChargingLimitMargin;
    private final long mChargingTimeMargin;

    // Guarded by this provider's monitor, including the alarm callback.
    private long mStartTime;
    private long mTargetTime;
    private int mScheduleMode;
    private boolean mReleased;
    private long mRetryDelay = INITIAL_RETRY_MS;
    private ReleaseAlarm mReleaseAlarm;

    public Limit(IChargingControl chargingControl, Context context) {
        super(context, chargingControl);

        boolean isBypassSupported = isHALModeSupported(ChargingControlSupportedMode.BYPASS);
        if (!isBypassSupported) {
            mChargingLimitMargin = mContext.getResources().getInteger(
                    R.integer.config_chargingControlBatteryRechargeMargin);
        } else {
            mChargingLimitMargin = 1;
        }
        mChargingTimeMargin = mContext.getResources().getInteger(
                R.integer.config_chargingControlTimeMargin) * 60_000L;
        Log.i(TAG, "isBypassSupported: " + isBypassSupported);
    }

    @Override
    protected synchronized boolean onBatteryChanged(float currentPct, int targetPct) {
        clearSchedule();
        Log.i(TAG, "Current battery level: " + currentPct + ", target: " + targetPct);
        return setChargingLimit(targetPct);
    }

    protected long currentTimeMillis() {
        return System.currentTimeMillis();
    }

    @Override
    protected synchronized boolean onBatteryChanged(float batteryPct, long startTime,
            long targetTime, int configMode) {
        final long now = currentTimeMillis();
        Intent status = mContext.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED),
                Context.RECEIVER_EXPORTED);
        if (status == null || status.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) <= 0
                || (configMode != MODE_AUTO && configMode != MODE_MANUAL)
                || startTime < 0 || startTime > now || now >= targetTime) {
            onReset();
            return false;
        }

        if (mStartTime != startTime || mTargetTime != targetTime || mScheduleMode != configMode) {
            // An estimate sampled while a previous cap is active can be unavailable.
            if (!resetAndRelease()) return false;
            mReleased = false;
            mStartTime = startTime;
            mTargetTime = targetTime;
            mScheduleMode = configMode;
        }

        if (mReleased) return release();
        if (mReleaseAlarm != null) {
            if (now >= mReleaseAlarm.mAt) return release();
            return true;
        }
        if (!(batteryPct >= HOLD_LEVEL && batteryPct <= 100)) return setChargingLimit(100);

        long remaining = getRemainingChargeTime();
        if (remaining < 0 || mChargingTimeMargin < 0
                || remaining > Long.MAX_VALUE - mChargingTimeMargin) {
            // No estimate yet. Leave charging enabled and retry on a later battery event.
            setChargingLimit(100);
            return false;
        }
        remaining += mChargingTimeMargin;
        if (remaining >= targetTime - now) return release();

        // Arm the wakeup before applying the cap. A held device may send no battery events.
        if (armRelease(targetTime - remaining) && setChargingLimit(HOLD_LEVEL)) return true;
        release();
        return false;
    }

    private boolean armRelease(long time) {
        AlarmManager alarms = mContext.getSystemService(AlarmManager.class);
        if (alarms == null) return false;
        mReleaseAlarm = new ReleaseAlarm(alarms, time);
        try {
            alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, time,
                    TAG + ":release", mContext.getMainExecutor(), null, mReleaseAlarm);
            return true;
        } catch (RuntimeException e) {
            Log.e(TAG, "Failed to schedule charging release", e);
            cancelReleaseAlarm();
            return false;
        }
    }

    private long getRemainingChargeTime() {
        BatteryStatsManager manager = mContext.getSystemService(BatteryStatsManager.class);
        if (manager == null) return -1;
        try (BatteryUsageStats stats = manager.getBatteryUsageStats()) {
            return stats == null ? -1 : stats.getChargeTimeRemainingMs();
        } catch (IOException | RuntimeException e) {
            Log.e(TAG, "Failed to read remaining charge time", e);
            return -1;
        }
    }

    private final class ReleaseAlarm implements AlarmManager.OnAlarmListener {
        private final AlarmManager mAlarms;

        private final long mAt;

        ReleaseAlarm(AlarmManager alarms, long at) {
            mAlarms = alarms;
            mAt = at;
        }

        @Override
        public void onAlarm() {
            synchronized (Limit.this) {
                if (mReleaseAlarm != this) return;
                mReleaseAlarm = null; // Already delivered.
                release();
            }
        }
    }

    private void cancelReleaseAlarm() {
        ReleaseAlarm alarm = mReleaseAlarm;
        mReleaseAlarm = null;
        if (alarm != null) {
            try {
                alarm.mAlarms.cancel(alarm);
            } catch (RuntimeException e) {
                Log.e(TAG, "Failed to cancel charging release", e);
            }
        }
    }

    private boolean release() {
        if (!mReleased) {
            cancelReleaseAlarm();
            mReleased = true;
        }
        if (setChargingLimit(100)) {
            cancelReleaseAlarm();
            mRetryDelay = INITIAL_RETRY_MS;
            return true;
        }

        // A transient HAL outage must not strand a held battery without another wakeup.
        if (mReleaseAlarm == null) {
            long now = currentTimeMillis();
            if (now >= 0 && now <= Long.MAX_VALUE - mRetryDelay && armRelease(now + mRetryDelay)) {
                mRetryDelay = Math.min(MAX_RETRY_MS, mRetryDelay * 2);
            }
        }
        return false;
    }

    private void clearSchedule() {
        cancelReleaseAlarm();
        mTargetTime = 0;
        mStartTime = 0;
        mScheduleMode = 0;
        mRetryDelay = INITIAL_RETRY_MS;
        mReleased = false;
    }

    @Override
    protected void onEnabled() {
        onReset();
    }

    @Override
    protected void onDisable() {
        onReset();
    }

    // Discard the old schedule, but keep retrying an unacknowledged release after disable
    // or schedule removal. Further reset events must not keep postponing its retry alarm.
    private boolean resetAndRelease() {
        if (mScheduleMode != 0 || !mReleased) clearSchedule();
        return release();
    }

    @Override
    protected synchronized void onReset() {
        resetAndRelease();
    }

    @Override
    protected IChargingControl getChargingControl() {
        // The vendor service may have restarted since this provider was constructed.
        return IChargingControl.Stub.asInterface(ServiceManager.checkService(
                IChargingControl.DESCRIPTOR + "/default"));
    }

    private boolean setChargingLimit(int targetPct) {
        try {
            IChargingControl control = getChargingControl();
            if (control == null) return false;
            if (control.getChargingLimit().max != targetPct) {
                ChargingLimitInfo limit = new ChargingLimitInfo();
                if (targetPct == 100) {
                    limit.min = 0;
                } else {
                    limit.min = targetPct - mChargingLimitMargin;
                }
                limit.max = targetPct;
                control.setChargingLimit(limit);
            }
            return true;
        } catch (Exception e) {
            Log.e(TAG, "Failed to set charging limit", e);
            return false;
        }
    }

    @Override
    public boolean isSupported() {
        return isHALModeSupported(ChargingControlSupportedMode.LIMIT);
    }

    @Override
    public boolean requiresBatteryLevelMonitoring() {
        return !isHALModeSupported(ChargingControlSupportedMode.BYPASS);
    }

    @Override
    public boolean isChargingControlModeSupported(int mode) {
        return mode == MODE_AUTO || mode == MODE_MANUAL || mode == MODE_LIMIT;
    }

    @Override
    public void dump(PrintWriter pw) {
        pw.println("Provider: " + getClass().getName());
    }
}
