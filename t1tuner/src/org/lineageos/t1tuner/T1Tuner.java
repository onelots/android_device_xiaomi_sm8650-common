/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.t1tuner;

import android.app.Application;
import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothHeadset;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.wifi.SupplicantState;
import android.net.wifi.WifiManager;
import android.os.SystemProperties;
import android.telephony.AccessNetworkConstants.AccessNetworkType;
import android.telephony.CellInfo;
import android.telephony.SignalStrength;
import android.telephony.SignalStrengthUpdateRequest;
import android.telephony.SignalThresholdInfo;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyCallback;
import android.telephony.TelephonyManager;
import android.util.Log;

import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Drives the Surge T1 antenna tuner GPIOs from the radio state, per me_config.xml. */
public class T1Tuner extends Application {
    private static final String TAG = "T1Tuner";
    private static final String CONFIG = "/odm/etc/me_config.xml";
    private static final String GPIO_CTRL = "/proc/modem_t1_gpio_ctrl";
    // Stand-in for the stock modem "weak signal" indication, which AOSP cannot receive
    private static final int WEAK_ENTER_DBM = -112;
    private static final int WEAK_EXIT_DBM = -108;
    private static final int HOOK_REQ_OEM_COMMON = 0x802aa;
    private static final int HOOK_EVENT_MODEM_ENHANCE = 0x64;

    private T1Rules mRules;
    private TelephonyManager mTelephony;
    private WifiManager mWifi;
    private BluetoothAdapter mBluetooth;
    private boolean mInCall, mWeak;
    private int mGpioMode = -1, mModemMode = -1;
    // com.qualcomm.qcrilhook.QcRilHook, only reachable by reflection: it ships as a prebuilt dex
    private Object mHook;

    private final BroadcastReceiver mReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (SubscriptionManager.ACTION_DEFAULT_SUBSCRIPTION_CHANGED.equals(
                    intent.getAction())) {
                requestSignalReports();
            }
            update();
        }
    };

    private class Callback extends TelephonyCallback implements
            TelephonyCallback.CallStateListener, TelephonyCallback.SignalStrengthsListener {
        @Override
        public void onCallStateChanged(int state) {
            mInCall = state == TelephonyManager.CALL_STATE_OFFHOOK;
            update();
        }

        @Override
        public void onSignalStrengthsChanged(SignalStrength strength) {
            int dbm = strength.getDbm();
            mWeak = dbm == CellInfo.UNAVAILABLE || dbm < (mWeak ? WEAK_EXIT_DBM : WEAK_ENTER_DBM);
            update();
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        if ("1".equals(SystemProperties.get("persist.radio.factorybuild"))) {
            return;
        }
        try (InputStream in = new FileInputStream(CONFIG)) {
            mRules = new T1Rules(in, SystemProperties.get("ro.boot.hardware.sku"), SystemProperties.get("ro.boot.hwc"));
        } catch (Exception e) {
            Log.e(TAG, "Failed to load " + CONFIG, e);
            return;
        }
        mTelephony = getSystemService(TelephonyManager.class);
        mWifi = getSystemService(WifiManager.class);
        mBluetooth = getSystemService(BluetoothManager.class).getAdapter();

        IntentFilter filter = new IntentFilter();
        filter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
        filter.addAction(BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED);
        filter.addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED);
        filter.addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED);
        filter.addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION);
        filter.addAction(WifiManager.WIFI_AP_STATE_CHANGED_ACTION);
        filter.addAction(SubscriptionManager.ACTION_DEFAULT_SUBSCRIPTION_CHANGED);
        // Exported: the Bluetooth stack does not broadcast as system; all actions are protected
        registerReceiver(mReceiver, filter, Context.RECEIVER_EXPORTED);

        mTelephony.registerTelephonyCallback(getMainExecutor(), new Callback());
        requestSignalReports();
        try {
            Class<?> callback = Class.forName("com.qualcomm.qcrilhook.QcRilHookCallback");
            mHook = Class.forName("com.qualcomm.qcrilhook.QcRilHook")
                    .getConstructor(Context.class, callback)
                    .newInstance(this, Proxy.newProxyInstance(callback.getClassLoader(),
                            new Class<?>[] {callback}, (proxy, method, args) -> {
                                switch (method.getName()) {
                                    case "onQcRilHookReady":
                                        getMainThreadHandler().post(this::update);
                                        return null;
                                    case "equals":
                                        return proxy == args[0];
                                    case "hashCode":
                                        return System.identityHashCode(proxy);
                                    case "toString":
                                        return TAG;
                                    default:
                                        return null;
                                }
                            }));
        } catch (ReflectiveOperationException e) {
            Log.e(TAG, "No QcRilHook, the modem will not be told the T1 mode: " + e);
        }
        update();
    }

    private void update() {
        boolean btOn = mBluetooth != null && mBluetooth.isEnabled();
        Map<String, Integer> state = new HashMap<>();
        state.put("bt", btOn && (isConnected(BluetoothProfile.HEADSET)
                || isConnected(BluetoothProfile.A2DP)) ? 1 : 0);
        state.put("bt1", btOn
                && mBluetooth.getConnectionState() == BluetoothAdapter.STATE_CONNECTED ? 1 : 0);
        state.put("wifi", mWifi.getConnectionInfo().getSupplicantState()
                == SupplicantState.COMPLETED ? 1 : 0);
        state.put("hotspot", mWifi.isWifiApEnabled() ? 1 : 0);
        // shortcut: IMS state of the default SIM only, upgrade if CS/IMS rules ever diverge
        state.put("voice", !mInCall ? 0 : mTelephony.isImsRegistered() ? 2 : 1);
        state.put("weak1", mWeak ? 1 : 0);
        // shortcut: ntn stays 0 (no NTN on AOSP aurora), feed ServiceState if that changes

        int mode = mRules.mode(state);
        String pattern = mRules.pattern(mode);
        if (pattern == null) {
            return;
        }
        if (mode != mGpioMode) {
            try (FileOutputStream out = new FileOutputStream(GPIO_CTRL)) {
                out.write(pattern.getBytes());
                mGpioMode = mode;
                Log.i(TAG, state + " -> mode " + mode + " (" + pattern + ")");
            } catch (Exception e) {
                Log.e(TAG, "Failed to write " + GPIO_CTRL + ": " + e);
                return;
            }
        }
        if (mode != mModemMode && sendModeToModem(mode)) {
            mModemMode = mode;
        }
    }

    /** Tells the modem which antenna mode the GPIOs are in, as the stock framework does. */
    private boolean sendModeToModem(int mode) {
        if (mHook == null) {
            return false;
        }
        // Modem-enhance message {main 4, sub 7, mode} in its OEM hook envelope; the 16
        // trailing zero bytes are what stock sends
        ByteBuffer body = ByteBuffer.allocate(36).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(HOOK_EVENT_MODEM_ENHANCE).putInt(12).putInt(4).putInt(7).putInt(mode);
        try {
            Object reply = mHook.getClass()
                    .getMethod("sendQcRilHookMsg", int.class, byte[].class, int.class)
                    .invoke(mHook, HOOK_REQ_OEM_COMMON, body.array(), 0);
            Object error = reply.getClass().getField("exception").get(reply);
            Object result = reply.getClass().getField("result").get(reply);
            // Reply: {hook status, length, main, sub, result}, all zero status/result on success
            if (error == null && result instanceof byte[] && ((byte[]) result).length >= 20) {
                ByteBuffer r = ByteBuffer.wrap((byte[]) result).order(ByteOrder.LITTLE_ENDIAN);
                if (r.getInt(0) == 0 && r.getInt(16) == 0) {
                    return true;
                }
            }
            Log.w(TAG, "Modem refused T1 mode " + mode + ": " + error);
        } catch (ReflectiveOperationException e) {
            Log.w(TAG, "Failed to send T1 mode " + mode + ": " + e);
        }
        return false;
    }

    /**
     * Keeps signal reports coming with the screen off (in-call, phone at the ear). Requests are
     * per subscription, so this is repeated whenever the default one changes (SIM loaded, swap).
     */
    private void requestSignalReports() {
        try {
            int[] thresholds = {WEAK_ENTER_DBM, WEAK_EXIT_DBM};
            mTelephony.setSignalStrengthUpdateRequest(new SignalStrengthUpdateRequest.Builder()
                    .setSignalThresholdInfos(List.of(
                            new SignalThresholdInfo.Builder()
                                    .setRadioAccessNetworkType(AccessNetworkType.EUTRAN)
                                    .setSignalMeasurementType(
                                            SignalThresholdInfo.SIGNAL_MEASUREMENT_TYPE_RSRP)
                                    .setThresholds(thresholds)
                                    .build(),
                            new SignalThresholdInfo.Builder()
                                    .setRadioAccessNetworkType(AccessNetworkType.NGRAN)
                                    .setSignalMeasurementType(
                                            SignalThresholdInfo.SIGNAL_MEASUREMENT_TYPE_SSRSRP)
                                    .setThresholds(thresholds)
                                    .build()))
                    .setReportingRequestedWhileIdle(true)
                    .build());
        } catch (RuntimeException e) {
            Log.w(TAG, "Signal reports while idle not requested: " + e);
        }
    }

    private boolean isConnected(int profile) {
        return mBluetooth.getProfileConnectionState(profile) == BluetoothProfile.STATE_CONNECTED;
    }
}
