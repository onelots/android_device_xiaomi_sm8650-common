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

    private T1Rules mRules;
    private TelephonyManager mTelephony;
    private WifiManager mWifi;
    private BluetoothAdapter mBluetooth;
    private boolean mInCall, mWeak;
    private String mLastPattern;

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

        String pattern = mRules.pattern(state);
        if (pattern == null || pattern.equals(mLastPattern)) {
            return;
        }
        try (FileOutputStream out = new FileOutputStream(GPIO_CTRL)) {
            out.write(pattern.getBytes());
            mLastPattern = pattern;
            Log.i(TAG, state + " -> " + pattern);
        } catch (Exception e) {
            Log.e(TAG, "Failed to write " + GPIO_CTRL + ": " + e);
        }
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
