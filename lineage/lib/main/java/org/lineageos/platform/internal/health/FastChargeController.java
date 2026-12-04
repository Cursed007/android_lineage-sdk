/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.platform.internal.health;

import android.content.ContentResolver;
import android.content.Context;
import android.content.res.Resources;
import android.net.Uri;
import android.os.Handler;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.os.ServiceSpecificException;
import android.os.UserHandle;
import android.util.Log;

import com.android.internal.util.ArrayUtils;

import lineageos.providers.LineageSettings;

import org.lineageos.platform.internal.R;

import vendor.lineage.health.FastChargeMode;
import vendor.lineage.health.IFastCharge;

import java.io.PrintWriter;
import java.util.stream.IntStream;
import java.util.stream.Stream;

public class FastChargeController extends LineageHealthFeature {
    private static final String SERVICE_NAME = IFastCharge.DESCRIPTOR + "/default";

    private final int[] mChargingSpeedValues;
    private final ContentResolver mContentResolver;
    private IFastCharge mFastCharge;

    // Settings uris
    private final Uri MODE_URI = LineageSettings.System.getUriFor(
            LineageSettings.System.FAST_CHARGE_MODE);

    public FastChargeController(Context context, Handler handler) {
        super(context, handler);

        mContentResolver = mContext.getContentResolver();
        mFastCharge = IFastCharge.Stub.asInterface(
                ServiceManager.waitForDeclaredService(SERVICE_NAME));

        Resources res = mContext.getResources();
        mChargingSpeedValues = Stream.of(res.getStringArray(R.array.charging_speed_values))
                .mapToInt(Integer::parseInt)
                .filter(mode -> mode == FastChargeMode.NONE
                        || mode == FastChargeMode.FAST_CHARGE
                        || mode == FastChargeMode.SUPER_FAST_CHARGE)
                .toArray();

        if (mFastCharge == null) {
            Log.i(TAG, "Fast charge HAL not found");
        }
    }

    private IFastCharge getFastCharge() {
        if (mFastCharge == null || !mFastCharge.asBinder().isBinderAlive()) {
            // The Dash HAL restores its accepted policy before starting its worker.
            mFastCharge = IFastCharge.Stub.asInterface(ServiceManager.checkService(SERVICE_NAME));
        }
        return mFastCharge;
    }

    @Override
    public boolean isSupported() {
        return getSupportedFastChargeModes().length != 0;
    }

    public synchronized int[] getSupportedFastChargeModes() {
        return getSupportedFastChargeModes(getFastCharge());
    }

    private int[] getSupportedFastChargeModes(IFastCharge fastCharge) {
        if (fastCharge == null) {
            return new int[0];
        }

        try {
            long supportedFastChargeModes = fastCharge.getSupportedFastChargeModes();
            return IntStream.of(mChargingSpeedValues)
                    .filter(mode -> (supportedFastChargeModes & mode) != 0)
                    .toArray();
        } catch (RemoteException | ServiceSpecificException | IllegalStateException e) {
            Log.w(TAG, "Could not read supported fast charge modes", e);
            return new int[0];
        }
    }

    public synchronized int getFastChargeMode() {
        return getPreferredMode(getSupportedFastChargeModes(getFastCharge()));
    }

    private int getPreferredMode(int[] supportedFastChargeModes) {
        if (supportedFastChargeModes.length == 0) {
            return FastChargeMode.NONE;
        }

        int defaultMode = supportedFastChargeModes[supportedFastChargeModes.length - 1];
        int mode = getInt(LineageSettings.System.FAST_CHARGE_MODE, defaultMode);
        return ArrayUtils.contains(supportedFastChargeModes, mode) ? mode : defaultMode;
    }

    public synchronized boolean setFastChargeMode(int mode) {
        IFastCharge fastCharge = getFastCharge();
        if (fastCharge == null) {
            Log.w(TAG, "Fast charge HAL unavailable for mode " + mode);
            return false;
        }
        int[] supportedModes = getSupportedFastChargeModes(fastCharge);
        if (!ArrayUtils.contains(supportedModes, mode)) {
            Log.w(TAG, "Unsupported fast charge mode " + mode);
            return false;
        }
        Integer previousMode = getModeBeforeChange(fastCharge, supportedModes);
        if (previousMode == null || !applyMode(fastCharge, mode)) {
            return false;
        }

        try {
            if (LineageSettings.System.putIntForUser(mContentResolver,
                    LineageSettings.System.FAST_CHARGE_MODE, mode, UserHandle.USER_CURRENT)) {
                return true;
            }
            Log.w(TAG, "Could not save accepted fast charge mode " + mode);
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not save accepted fast charge mode " + mode, e);
        }
        if (previousMode != mode && !applyMode(fastCharge, previousMode)) {
            Log.w(TAG, "Could not restore previous fast charge mode " + previousMode
                    + " after Settings rejected mode " + mode);
        }
        return false;
    }

    private Integer getModeBeforeChange(IFastCharge fastCharge, int[] supportedModes) {
        try {
            int mode = fastCharge.getFastChargeMode();
            if (ArrayUtils.contains(supportedModes, mode)) {
                return mode;
            }
            Log.w(TAG, "Fast charge HAL returned unsupported previous mode " + mode);
        } catch (RemoteException | ServiceSpecificException | IllegalStateException e) {
            Log.w(TAG, "Could not read the previous fast charge mode from the HAL", e);
        }
        try {
            return getPreferredMode(supportedModes);
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not read the previous fast charge preference", e);
            return null;
        }
    }

    @Override
    public void onStart() {
        registerSettings(MODE_URI);
        handleSettingChange();
    }

    private synchronized void handleSettingChange() {
        IFastCharge fastCharge = getFastCharge();
        int[] supportedModes = getSupportedFastChargeModes(fastCharge);
        if (supportedModes.length != 0) {
            applyMode(fastCharge, getPreferredMode(supportedModes));
        }
    }

    private boolean applyMode(IFastCharge fastCharge, int mode) {
        try {
            int acceptedMode = fastCharge.setFastChargeMode(mode);
            if (acceptedMode == mode) {
                return true;
            }
            Log.w(TAG, "Fast charge HAL returned mode " + acceptedMode + " for request " + mode);
        } catch (RemoteException | ServiceSpecificException | IllegalStateException e) {
            Log.w(TAG, "Fast charge HAL could not accept mode " + mode, e);
        }
        return false;
    }

    @Override
    protected void onSettingsChanged(Uri uri) {
        handleSettingChange();
    }

    @Override
    public void dump(PrintWriter pw) {
        pw.println();
        pw.println("FastChargeController Configuration:");
        pw.println("  Mode: " + getFastChargeMode());
        pw.println();
    }
}
