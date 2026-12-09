/* SPDX-License-Identifier: Apache-2.0 */
package com.xiaomi.bluetooth.earbuds;

// Only the pinned SDK classes are loaded; the OEM Application and services never run.
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.SystemClock;
import android.util.Log;

import dalvik.system.PathClassLoader;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

final class MmaBackend implements EarbudsBackend {
    interface Callback {
        void onState(int mode, int modeMask, boolean busy, boolean error);
    }

    interface FeatureCallback {
        void onFeature(int feature, int state, boolean busy, boolean error);
    }

    private static final String TAG = "AthensEarbudsMma";
    private static final String SDK = "com.xiaomi.aivsbluetoothsdk.";
    private static final int GET_TARGET_INFO = 2;
    private static final int GET_DEVICE_RUN_INFO = 9;
    private static final int REPORT_DEVICE_STATUS = 14;
    private static final int ANC_CONFIG = 11;
    private static final int RING_CONFIG = 9;
    private static final int WEAR_CONFIG = 12;
    private static final int FEATURE_AUTO_PLAY = 0;
    private static final int FEATURE_AUTO_ANC = 3;
    private static final int FEATURE_ANC_STRENGTH = 4;
    private static final int FEATURE_SOUND_PRESET = 5;
    private static final int FEATURE_SPATIAL = 6;
    private static final int FEATURE_SPATIAL_SCENE = 7;
    private static final int FEATURE_FIRST_GESTURE = 8;
    private static final int FEATURE_FIRST_EQ_BAND = 18;
    private static final int FEATURE_AUTO_ANSWER = 26;
    private static final int FIRST_CASE_SOUND = 28;
    private static final int FIRST_CASE_VOLUME = 31;
    private static final int CASE_SOUND_CONFIG = 115;
    private static final int CASE_SOUND_WRITE = 116;
    private static final int FEATURE_END_EQ_BAND = FEATURE_AUTO_ANSWER;
    private static final int NAME_LIMIT_BYTES = 26;
    private static final int[] GESTURES = {4, 1, 2, 3, 5}; // Single, double, triple, hold, slide.
    private static final int[] EQ_FREQUENCIES = {62, 125, 250, 500, 1000, 2000, 4000, 8000};
    private static final byte[] EQ_SAVE_HEADER = {1, 10, 1, 1, 1, 0, 8};
    private static final int[] FEATURE_CONFIGS = {
        0, 4, 15, 37, ANC_CONFIG, 7, 30, 54,
        2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
        55, 55, 55, 55, 55, 55, 55, 55,
        3, 41,
        CASE_SOUND_CONFIG, CASE_SOUND_CONFIG, CASE_SOUND_CONFIG,
        CASE_SOUND_CONFIG, CASE_SOUND_CONFIG, CASE_SOUND_CONFIG
    };
    // The 406 target-info response identifies Buds 6 as VID 0x2717 / PID 0x50ea.
    private static final int XIAOMI_VENDOR_ID = 0x2717;
    private static final int BUDS_6_PRODUCT_ID = 0x50ea;
    private static final int RUN_INFO_AUTO_PLAY = 10;
    private static final int SET_TARGET_AUTO_PLAY = 6;
    private static final int MODE_OFF_AND_ANC = (1 << 0) | (1 << 1);
    private static final int MIUI_ROLE = 1;
    private static final long MODE_CONFIRM_INTERVAL_MS = 350;
    private static final int MODE_CONFIRM_ATTEMPTS = 4;
    private static final long BATTERY_POLL_INTERVAL_MS = 4000;
    private static final long BATTERY_EXPIRY_MS = 12000;
    private static final long WEAR_EXPIRY_MS = 10000;
    private static final long RING_DURATION_MS = 10000;
    private static final long RING_ACK_MS = 2500;
    private static final long RING_CLOSE_MS = 1000;
    private static final Class<?>[] NONE = new Class<?>[0];
    private static ClassLoader sLoader;
    private final Handler mHandler;
    private final Context mContext;
    private final Callback mCallback;
    private final BiConsumer<int[], Integer> mBatteryCallback;
    private final FeatureCallback mFeatureCallback;
    private final Consumer<Bundle> mInfoCallback;
    private final Object mEngine;
    private final Class<?> mDeviceClass, mParamClass, mCommandClass, mCallbackClass;
    private final Class<?> mEventClass, mConfigClass;
    private final Class<?> mReceiverClass, mDeviceInfoClass, mParserClass;
    private final Object mRouter, mReceiver;
    private final Object mListener;
    private BluetoothDevice mControlDevice;
    private boolean mBleControl;
    private String mName, mFirmware, mRequestedName;
    private boolean mNameError, mNameWriteSent;
    private final Runnable mRenameTimeout = () -> finishRename(true);
    private boolean mReceiverRegistered;
    private Object mDevice;
    private BluetoothDevice mTarget;
    private BluetoothLeScanner mScanner;
    private boolean mTriedBle;
    private int mConfigType = -1;
    private int mMode = -1;
    private int mModeMask;
    private int mRequestedMode = -1;
    private final int[] mFeatures = new int[FEATURE_CONFIGS.length];
    private boolean mBuds6;
    private int mSpatialConfig;
    private int mControlVersion;
    private final int[] mFeatureVersions = new int[FEATURE_CONFIGS.length];
    private byte[] mEqualizer;
    private final boolean[] mFeatureErrors = new boolean[mFeatures.length];
    private int mRequestedFeature = -1;
    private int mRequestedValue;
    private int mModeVersion;
    private int mWriteModeVersion;
    private int mConfirmAttempts;
    private final byte[] mLevels = new byte[3];
    private boolean mClosed, mReading, mReady, mModeError;
    private boolean mHasBattery;
    private int mBatteryVersion;
    private int mConnectedSides;
    private boolean mBothBudsCharging;
    private final int[] mCaseVolumeMax = new int[3];
    private int mWearFlags = -1, mWearVersion;
    private long mWearTime;
    private int mRingState = -1, mPendingRing = -1;
    private boolean mRingError, mMayBeRinging, mRetriedRingStop;
    private Runnable mAfterRingClose;
    private final Runnable mWearExpiry = () -> {
        publishInfo();
        stopRingIfUnavailable();
    };
    private final Runnable mRingAutoStop = () -> ring(0);
    private final Runnable mRingAckTimeout = this::onRingAckTimeout;
    private final Runnable mRingCloseTimeout = this::finishRingClose;
    private final Runnable mPoll = () -> readMode(false);
    private final Runnable mConfirm = this::confirmWrite;
    private final Runnable mBatteryPoll = this::requestBattery;
    private final Runnable mBatteryExpiry = this::clearBattery;
    private final Runnable mConnectTimeout = this::connectionFailed;
    private final ScanCallback mScanCallback =
            new ScanCallback() {
                @Override
                public void onScanResult(int callbackType, ScanResult result) {
                    mHandler.post(() -> onBleResult(result));
                }

                @Override
                public void onScanFailed(int errorCode) {
                    mHandler.post(
                            () -> {
                                if (mScanner != null) failConnection();
                            });
                }
            };

    MmaBackend(Context context, Handler handler, Callback callback,
            BiConsumer<int[], Integer> batteryCallback, FeatureCallback featureCallback,
            Consumer<Bundle> infoCallback) throws ReflectiveOperationException {
        mHandler = handler;
        mContext = context;
        mCallback = callback;
        mBatteryCallback = batteryCallback;
        mFeatureCallback = featureCallback;
        mInfoCallback = infoCallback;
        Arrays.fill(mFeatures, -1);
        if (sLoader == null) {
            final File authLibrary;
            try {
                // System-app JNI entries are symlinks into system_ext/lib64. The linker
                // checks the resolved file against this loader's native search paths.
                authLibrary =
                        new File(context.getApplicationInfo().nativeLibraryDir,
                                "libxm_bluetooth.so").getCanonicalFile();
            } catch (IOException e) {
                throw new IllegalStateException("Could not resolve earbud authentication library", e);
            }
            ClassLoader loader =
                    new PathClassLoader(
                            "/system_ext/etc/earbuds/BluetoothExtension.apk",
                            authLibrary.getParent(),
                            context.getClassLoader());
            // The OEM initializer catches UnsatisfiedLinkError and otherwise leaves every
            // authentication request silently disabled until our connection timeout.
            Class<?> auth = Class.forName(SDK + "impl.BluetoothAuth", true, loader);
            Field bootStatus = auth.getDeclaredField("mBootStatus");
            bootStatus.setAccessible(true);
            if (bootStatus.getInt(null) == -1) {
                throw new UnsatisfiedLinkError("Earbud authentication library failed to initialize");
            }
            sLoader = loader;
        }
        // DataHandler routes through this same OEM singleton, including its native auth.
        Object manager =
                type("com.xiaomi.bluetooth.mma.h")
                        .getMethod("e", Context.class)
                        .invoke(null, context);
        mEngine = call(manager, "g", NONE);
        Object config = call(mEngine, "getBluetoothConfig", NONE);
        call(
                config,
                "putBoolean",
                new Class<?>[] {String.class, boolean.class},
                "rcsp.debug_voice_file",
                false);
        mDeviceClass = type(SDK + "db.BluetoothDeviceExt");
        mParamClass = type(SDK + "protocol.rcsp.base.BaseParam");
        mCommandClass = type(SDK + "protocol.rcsp.base.CommandBase");
        mCallbackClass = type(SDK + "interfaces.CommandCallback");
        mEventClass = type(SDK + "interfaces.IBluetoothEventListener");
        mConfigClass = type(SDK + "protocol.rcsp.data.CommonConfig");
        mReceiverClass = type("com.xiaomi.bluetooth.mma.i$c");
        mDeviceInfoClass = type(SDK + "db.BluetoothDeviceInfo");
        mParserClass = type(SDK + "utils.CommonUtil$AddDataToParse");
        mRouter =
                type("com.xiaomi.bluetooth.mma.i")
                        .getMethod("e", Context.class)
                        .invoke(null, context);
        mReceiver =
                proxy(
                        mReceiverClass,
                        (name, args) -> {
                            if (name.equals("c")
                                    && mControlDevice != null
                                    && mControlDevice.equals(args[0])) {
                                onControlData((byte[]) args[1]);
                            }
                        });
        mListener =
                proxy(
                        mEventClass,
                        (name, args) -> {
                            if (mClosed
                                    || mDevice == null
                                    || args == null
                                    || args.length == 0
                                    || !isCurrentDevice(args[0])) return;
                            if (name.equals("onConnection")) {
                                int state = (Integer) args[1];
                                if (state == 4 && !mReady) {
                                    mDevice = args[0];
                                    mReady = true;
                                    mHandler.removeCallbacks(mConnectTimeout);
                                    try {
                                        registerControlReceiver();
                                        discover();
                                        requestBattery();
                                    } catch (ReflectiveOperationException | RuntimeException e) {
                                        Log.w(TAG, "Could not register earbud reply receiver", e);
                                        failConnection();
                                    }
                                } else if (state == 0 || state == 5) {
                                    if (mReady) failConnection();
                                    else connectionFailed();
                                }
                            } else if (mReady && name.equals("onDeviceCommand")) {
                                onNotification(args[1]);
                            }
                        });
        call(mEngine, "addEventListener", new Class<?>[] {mEventClass}, mListener);
    }

    private void registerControlReceiver() throws ReflectiveOperationException {
        int channel = (Integer) call(mDevice, "getChannelType", NONE);
        mBleControl = channel == 0;
        mControlDevice =
                (BluetoothDevice)
                        call(mDevice, mBleControl ? "getBleDevice" : "getEdrDevice", NONE);
        int vendor = (Integer) call(mDevice, "getVendorID", NONE);
        int product = (Integer) call(mDevice, "getProductID", NONE);
        // Post-auth packets are routed by role, not back to the SDK's pending commands.
        // Register only after connection so m() reuses the authenticated control channel.
        call(
                mRouter,
                "m",
                new Class<?>[] {
                    BluetoothDevice.class, int.class, int.class, int.class, mReceiverClass
                },
                mControlDevice, vendor, product, MIUI_ROLE, mReceiver);
        mReceiverRegistered = true;
        // The SDK forwards role-7 broadcasts only to active clients on SPP.
        if (!(Boolean) call(mRouter, "o", new Class<?>[] {BluetoothDevice.class, int.class},
                mControlDevice, MIUI_ROLE)) {
            Log.w(TAG, "Could not subscribe to earbud broadcasts");
        }
    }

    private void onControlData(byte[] data) {
        try {
            Object devices = call(mEngine, "getConnectDeviceManager", NONE);
            Object info =
                    call(devices, "getBluetoothDeviceInfo",
                            new Class<?>[] {BluetoothDevice.class}, mControlDevice);
            if (info == null) return;
            Object handler = call(info, "getSendDataHandler", NONE);
            if (handler == null) return;
            Object parser = call(handler, "getRecvDataInterFace", NONE);
            // Invoke the public contract; its anonymous implementation is package-private.
            mParserClass.getMethod("addData", mDeviceInfoClass, byte[].class)
                    .invoke(parser, info, data);
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w(TAG, "Could not deliver earbud reply to SDK", e);
            failConnection();
        }
    }

    @Override
    public void connect(BluetoothDevice device) throws ReflectiveOperationException {
        mTarget = device;
        mDevice =
                mDeviceClass
                        .getConstructor(BluetoothDevice.class, BluetoothDevice.class)
                        .newInstance(null, device);
        call(mDevice, "setChannelType", new Class<?>[] {int.class}, 1);
        call(mDevice, "setIsDirectlyConnectSpp", new Class<?>[] {boolean.class}, true);
        mHandler.postDelayed(mConnectTimeout, 15000);
        int result = (Integer) call(mEngine, "connect", new Class<?>[] {mDeviceClass}, mDevice);
        if (result != 0) connectionFailed();
    }

    private boolean isCurrentDevice(Object reported) {
        if (reported == null) return false;
        try {
            // The SDK fills vendor/product IDs during auth, so equals() is unsuitable.
            int channel = (Integer) call(mDevice, "getChannelType", NONE);
            if ((Integer) call(reported, "getChannelType", NONE) != channel) return false;
            String address = (String) call(mDevice, "getAddress", NONE);
            return address != null && address.equals(call(reported, "getAddress", NONE));
        } catch (ReflectiveOperationException | RuntimeException e) {
            return false;
        }
    }

    private void onNotification(Object command) {
        try {
            int opcode = (Integer) call(command, "getOpCode", NONE);
            if (opcode != REPORT_DEVICE_STATUS && opcode != 244) return;
            Object param = call(command, "getParam", NONE);
            if (param == null) return;
            byte[] raw = (byte[]) call(param, "getParamData", NONE);
            if (opcode == 244) {
                if (raw == null || raw.length < 3) return;
                int type = ((raw[1] & 0xff) << 8) | (raw[2] & 0xff);
                if (type != ANC_CONFIG && !hasFeatureConfig(type)
                        && !(mBuds6 && (type == RING_CONFIG || type == WEAR_CONFIG))) return;
                if (type == WEAR_CONFIG && raw.length == 4 && raw[0] == 3) {
                    mWearVersion++;
                    updateWearFlags(raw[3] & 0xff);
                }
                if (type == ANC_CONFIG && raw.length == 5 && raw[0] == 4) {
                    rememberLevel(raw[3], raw[4]);
                }
                if (raw[0] == raw.length - 1 && !isWriting()) {
                    byte[] data = Arrays.copyOfRange(raw, 3, raw.length);
                    for (int feature = 1; feature < FEATURE_CONFIGS.length; feature++) {
                        if (FEATURE_CONFIGS[feature] == type && supportsFeature(feature)) {
                            updateFeature(feature, decodeFeatureValue(feature, data));
                        }
                    }
                }
            }
            int type = (Integer) call(command, "getType", NONE);
            if (type == 2 || type == 3) {
                call(
                        mEngine,
                        "sendCmdResponse",
                        new Class<?>[] {mDeviceClass, mCommandClass},
                        mDevice,
                        command);
            }
            if (opcode == REPORT_DEVICE_STATUS) {
                updateBattery(param);
                int mode = parseByteAttribute(raw, 4, 2);
                if (mode >= 0) {
                    mModeVersion++;
                    recordMode(mode);
                    if (mConfigType >= 0 && !isWriting()) publishMode();
                }
            } else if (raw != null && raw.length == 5 && raw[0] == 4
                    && raw[1] == 0 && raw[2] == RING_CONFIG && mBuds6) {
                onRingReport(raw[3] & 0xff, raw[4] & 0xff);
            } else if (mConfigType >= 0 && !isWriting()) {
                // Config notifications can change level preferences. Query the running mode.
                readMode(false);
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Log.w(TAG, "Could not handle earbud state notification", e);
        }
    }

    private void requestBattery() {
        if (mClosed) return;
        int version = mBatteryVersion;
        try {
            // The stock target-info command returns the three component battery levels.
            send(
                    GET_TARGET_INFO,
                    null,
                    response -> {
                        // A notification received during this read describes a newer sample.
                        if (mBatteryVersion == version) updateBattery(response);
                        discoverBuds6(response);
                        readDeviceInfo(response);
                        if (mBuds6 && mAfterRingClose == null) readWearFlags();
                        scheduleBatteryRead();
                    });
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Log.w(TAG, "Could not query earbud battery levels", e);
            scheduleBatteryRead();
        }
    }

    private void readDeviceInfo(Object response) {
        if (response == null) return;
        try {
            String name = (String) call(response, "getName", NONE);
            String firmware = (String) call(response, "getVersionName", NONE);
            boolean changed = false;
            if (name != null && !name.isBlank() && !name.equals(mName)) {
                mName = name;
                changed = true;
            }
            if (firmware != null && !firmware.isBlank() && !"0.0.0.0".equals(firmware)
                    && !firmware.equals(mFirmware)) {
                mFirmware = firmware;
                changed = true;
            }
            if (mNameWriteSent && mRequestedName != null && mRequestedName.equals(name)) {
                finishRename(false);
            } else if (changed) {
                publishInfo();
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Log.w(TAG, "Could not read earbud information", e);
        }
    }

    @Override
    public void rename(String name) {
        if (mClosed) return;
        if (isWriting() || !canRename() || name == null || name.isBlank() || name.equals(mName)
                || name.getBytes(StandardCharsets.UTF_8).length > NAME_LIMIT_BYTES
                || name.codePoints().anyMatch(Character::isISOControl)) {
            publishInfo();
            return;
        }
        mRequestedName = name;
        mNameError = false;
        mHandler.removeCallbacks(mPoll);
        publishInfo();
        if (!mReading) writePendingSetting();
    }

    private boolean canRename() {
        return mBuds6 && mBleControl && mName != null;
    }

    private void writeName() {
        try {
            byte[] name = mRequestedName.getBytes(StandardCharsets.UTF_8);
            byte[] data = {(byte) 0xff, 1, 2, 1, 3, (byte) (name.length + 1), 1};
            data = Arrays.copyOf(data, data.length + name.length + 1);
            System.arraycopy(name, 0, data, 7, name.length);
            data[data.length - 1] = (byte) 0xff;
            Object config = newConfig(22, data);
            Object configs = Array.newInstance(mConfigClass, 1);
            Array.set(configs, 0, config);
            // Stock carries the name payload in a parameterized config query.
            Object param = newParam("GetDeviceConfigParam", configs.getClass(), configs);
            String requested = mRequestedName;
            mNameWriteSent = true;
            mHandler.postDelayed(mRenameTimeout, 14000);
            send(243, param, response -> {
                if (mRequestedName == requested && response == null) finishRename(true);
            });
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Log.w(TAG, "Could not rename earbud", e);
            finishRename(true);
        }
    }

    private void finishRename(boolean error) {
        if (mRequestedName == null) return;
        mHandler.removeCallbacks(mRenameTimeout);
        mRequestedName = null;
        mNameWriteSent = false;
        mNameError = error;
        publishInfo();
        scheduleRead();
    }

    private void publishInfo() {
        Bundle info = new Bundle();
        info.putString("name", mName);
        info.putString("firmware", mFirmware);
        info.putBoolean("canRename", canRename());
        info.putBoolean("renameBusy", mRequestedName != null);
        info.putBoolean("renameError", mNameError);
        info.putBoolean("hasFind", mBuds6);
        info.putInt("findSides", getRingableSides());
        info.putInt("ringing", mRingState);
        info.putInt("ringPending", mPendingRing);
        info.putBoolean("ringMayBeActive", mMayBeRinging);
        info.putBoolean("ringError", mRingError);
        info.putBoolean("bothBudsCharging", mBothBudsCharging);
        info.putIntArray("caseVolumeMax", mCaseVolumeMax.clone());
        mInfoCallback.accept(info);
    }

    private void readWearFlags() {
        int version = ++mWearVersion;
        try {
            Object param = newParam("GetDeviceConfigParam", int[].class, new int[] {WEAR_CONFIG});
            send(243, param, response -> {
                if (version != mWearVersion) return;
                byte[] flags = readConfigValue(response, WEAR_CONFIG);
                if (flags != null && flags.length == 1) updateWearFlags(flags[0] & 0xff);
            });
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Log.w(TAG, "Could not read earbud wear state", e);
        }
    }

    private void updateWearFlags(int flags) {
        mWearFlags = flags;
        mWearTime = SystemClock.elapsedRealtime();
        mHandler.removeCallbacks(mWearExpiry);
        mHandler.postDelayed(mWearExpiry, WEAR_EXPIRY_MS);
        publishInfo();
        stopRingIfUnavailable();
    }

    private void stopRingIfUnavailable() {
        if (mPendingRing == 0 || !mMayBeRinging) return;
        int soundingSides = mPendingRing > 0 ? mPendingRing : mRingState;
        if (soundingSides > 0 && (getRingableSides() & soundingSides) != soundingSides) ring(0);
    }

    private int getRingableSides() {
        if (mWearFlags < 0 || SystemClock.elapsedRealtime() - mWearTime >= WEAR_EXPIRY_MS) return 0;
        // 406's wear state encodes left/right as bits 3/2 and their case positions as bits 1/0.
        int outOfEarAndCase = ((mWearFlags & 0x0a) == 0 ? 1 : 0)
                | ((mWearFlags & 0x05) == 0 ? 2 : 0);
        return mConnectedSides & outOfEarAndCase;
    }

    @Override
    public void ring(int sides) {
        if (mClosed || !mBuds6 || mAfterRingClose != null) return;
        if (sides < 0 || sides > 3 || (sides != 0
                && (mMayBeRinging || mRingState > 0 || isWriting() || (getRingableSides() & sides) != sides))) {
            publishInfo();
            return;
        }
        mPendingRing = sides;
        mRingError = false;
        mHandler.removeCallbacks(mRingAutoStop);
        if (sides != 0) {
            mRetriedRingStop = false;
            mMayBeRinging = true;
            mHandler.postDelayed(mRingAutoStop, RING_DURATION_MS);
        }
        publishInfo();
        mHandler.removeCallbacks(mRingAckTimeout);
        mHandler.postDelayed(mRingAckTimeout, RING_ACK_MS);
        sendRing(sides);
    }

    private void sendRing(int sides) {
        try {
            byte[] action = {(byte) (sides == 0 ? 0 : 1), (byte) (sides == 0 ? 3 : sides)};
            send(242, newConfigParam(RING_CONFIG, action), response -> {});
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Log.w(TAG, "Could not send earbud ring command", e);
        }
    }

    private void onRingReport(int running, int sides) {
        if (running > 1 || sides < 1 || sides > 3) return;
        int previous = Math.max(mRingState, 0);
        mRingState = running == 1 ? sides : previous & ~sides;
        if (mRingState == mPendingRing) {
            mPendingRing = -1;
            mRingError = false;
            mHandler.removeCallbacks(mRingAckTimeout);
        }
        if (mRingState == 0 && (sides == 3 || previous != 0)) {
            mMayBeRinging = mPendingRing > 0;
            if (!mMayBeRinging) mHandler.removeCallbacks(mRingAutoStop);
            if (mAfterRingClose != null && !mMayBeRinging) finishRingClose();
        }
        if (!mClosed) publishInfo();
    }

    private void onRingAckTimeout() {
        int requested = mPendingRing;
        mPendingRing = -1;
        if (requested > 0) {
            // The command may have taken effect even when the notification was lost.
            ring(0);
        } else if (requested == 0 && mMayBeRinging && !mRetriedRingStop) {
            mRetriedRingStop = true;
            ring(0);
        }
        mRingError = true;
        publishInfo();
    }

    @Override
    public void closeAfterStop(Runnable closed) {
        if (mMayBeRinging && mReady && !mClosed) {
            mAfterRingClose = closed;
            mPendingRing = 0;
            mHandler.removeCallbacks(mPoll);
            mHandler.removeCallbacks(mBatteryPoll);
            mHandler.removeCallbacks(mRingAutoStop);
            mHandler.removeCallbacks(mRingAckTimeout);
            mHandler.postDelayed(mRingCloseTimeout, RING_CLOSE_MS);
            sendRing(0);
        } else {
            close();
            closed.run();
        }
    }

    private void finishRingClose() {
        Runnable closed = mAfterRingClose;
        mAfterRingClose = null;
        close();
        if (closed != null) closed.run();
    }

    private void scheduleBatteryRead() {
        mHandler.removeCallbacks(mBatteryPoll);
        mHandler.postDelayed(mBatteryPoll, BATTERY_POLL_INTERVAL_MS);
    }

    private void updateBattery(Object state) {
        if (state == null) return;
        try {
            int[] raw = (int[]) call(state, "getMulQuantity", NONE);
            if (raw == null || raw.length != 3) return;
            int[] levels = new int[raw.length];
            int chargingMask = 0;
            for (int i = 0; i < raw.length; i++) {
                // Stock layout is left, right, case. Bit 7 indicates charging.
                int level = raw[i] & 0x7f;
                levels[i] = level <= 100 ? level : BluetoothDevice.BATTERY_LEVEL_UNKNOWN;
                if (levels[i] >= 0 && (raw[i] & 0x80) != 0) chargingMask |= 1 << i;
            }
            int connectedSides = 0;
            for (int side = 0; side < 2; side++) {
                if (levels[side] > 0 && (chargingMask & (1 << side)) == 0) {
                    connectedSides |= 1 << side;
                }
            }
            boolean bothCharging = (chargingMask & 3) == 3;
            if (mConnectedSides != connectedSides || mBothBudsCharging != bothCharging) {
                boolean startedCharging = bothCharging && !mBothBudsCharging;
                mConnectedSides = connectedSides;
                mBothBudsCharging = bothCharging;
                if (mBuds6) {
                    publishInfo();
                    if (startedCharging) readBuds6Controls(FIRST_CASE_SOUND, FEATURE_CONFIGS.length);
                }
                stopRingIfUnavailable();
            }
            mBatteryVersion++;
            mHasBattery = true;
            mHandler.removeCallbacks(mBatteryExpiry);
            mHandler.postDelayed(mBatteryExpiry, BATTERY_EXPIRY_MS);
            mBatteryCallback.accept(levels, chargingMask);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Log.w(TAG, "Could not read earbud battery levels", e);
        }
    }

    private void clearBattery() {
        if (!mHasBattery) return;
        mHasBattery = false;
        mConnectedSides = 0;
        mBothBudsCharging = false;
        if (mBuds6) publishInfo();
        stopRingIfUnavailable();
        int unknown = BluetoothDevice.BATTERY_LEVEL_UNKNOWN;
        mBatteryCallback.accept(new int[] {unknown, unknown, unknown}, 0);
    }

    private void connectionFailed() {
        if (mClosed) return;
        if (mTriedBle) {
            failConnection();
            return;
        }
        mTriedBle = true;
        mHandler.removeCallbacks(mConnectTimeout);
        try {
            if (mDevice != null) {
                call(mEngine, "disconnectChannel", new Class<?>[] {mDeviceClass}, mDevice);
                mDevice = null;
            }
            BluetoothManager manager = mContext.getSystemService(BluetoothManager.class);
            mScanner = manager.getAdapter().getBluetoothLeScanner();
            if (mScanner == null) {
                failConnection();
                return;
            }
            // Own scan callback: stopping it does not cancel another app's discovery.
            mScanner.startScan(mScanCallback);
            mHandler.postDelayed(mConnectTimeout, 10000);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            failConnection();
        }
    }

    private void onBleResult(ScanResult result) {
        if (mClosed || mScanner == null || result.getScanRecord() == null) return;
        try {
            Class<?> messageClass = type(SDK + "db.BleScanMessage");
            Object info = messageClass.getConstructor().newInstance();
            boolean parsed =
                    (Boolean)
                            type(SDK + "utils.ParseScanData")
                                    .getMethod("parseBleScanMsg", byte[].class, messageClass)
                                    .invoke(null, result.getScanRecord().getBytes(), info);
            if (!parsed) return;
            byte[] address = (byte[]) call(info, "getDeviceEdrAddress", NONE);
            String edr =
                    address != null && address.length == 6
                            ? (String)
                                    type(SDK + "utils.CHexConver")
                                            .getMethod("hexDataCovetToAddress", byte[].class)
                                            .invoke(null, address)
                            : result.getDevice().getAddress();
            // Names and proximity are insufficient to select someone else's earbud.
            if (!mTarget.getAddress().equalsIgnoreCase(edr)) return;
            stopBleScan();
            mHandler.removeCallbacks(mConnectTimeout);
            int vendor = (Integer) call(info, "getVendorID", NONE);
            int product = (Integer) call(info, "getProductID", NONE);
            mDevice =
                    mDeviceClass
                            .getConstructor(
                                    BluetoothDevice.class,
                                    int.class,
                                    int.class,
                                    byte[].class,
                                    int.class)
                            .newInstance(
                                    result.getDevice(), vendor, product, address, result.getRssi());
            call(mDevice, "setEdrDevice", new Class<?>[] {BluetoothDevice.class}, mTarget);
            call(mDevice, "setEdrAddress", new Class<?>[] {String.class}, mTarget.getAddress());
            call(mDevice, "setType", new Class<?>[] {int.class}, 3);
            call(mDevice, "setChannelType", new Class<?>[] {int.class}, 0);
            call(mDevice, "setIsConnectWithPair", new Class<?>[] {boolean.class}, false);
            mHandler.postDelayed(mConnectTimeout, 15000);
            int code = (Integer) call(mEngine, "connect", new Class<?>[] {mDeviceClass}, mDevice);
            if (code != 0) failConnection();
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Log.w(TAG, "Could not use BLE control advertisement", e);
            failConnection();
        }
    }

    private void stopBleScan() {
        if (mScanner != null) {
            try {
                mScanner.stopScan(mScanCallback);
            } catch (RuntimeException e) {
                Log.w(TAG, "Could not stop earbud scan", e);
            }
            mScanner = null;
        }
    }

    private void discover() {
        if (mClosed) return;
        try {
            Object param = newParam("GetDeviceConfigParam", int[].class,
                    new int[] {ANC_CONFIG});
            send(
                    243,
                    param,
                    response -> {
                        mConfigType = readLevelConfig(response) ? ANC_CONFIG : 0;
                        readMode(false);
                        discoverOptionalConfigs();
                    });
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            mConfigType = 0;
            readMode(false);
            discoverOptionalConfigs();
        }
    }

    private void discoverOptionalConfigs() {
        if (mClosed) return;
        try {
            Object param = newParam("GetDeviceConfigParam", int[].class,
                    new int[] {FEATURE_CONFIGS[1], FEATURE_CONFIGS[2]});
            send(243, param, response -> {
                for (int feature = 1; feature < FEATURE_AUTO_ANC; feature++) {
                    if (feature != mRequestedFeature) {
                        updateFeature(feature, readFeatureValue(response, feature));
                    }
                }
            });
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Log.w(TAG, "Could not query optional earbud controls", e);
        }
    }

    private void discoverBuds6(Object response) {
        if (mClosed || response == null || mBuds6) return;
        try {
            if ((Integer) call(response, "getVendorID", NONE) != XIAOMI_VENDOR_ID
                    || (Integer) call(response, "getProductID", NONE) != BUDS_6_PRODUCT_ID) {
                return;
            }
            mBuds6 = true;
            publishInfo();
            readBuds6Controls(FEATURE_AUTO_ANC, FEATURE_END_EQ_BAND);
            readBuds6Controls(FEATURE_AUTO_ANSWER, FEATURE_CONFIGS.length);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Log.w(TAG, "Could not read Buds 6 identity", e);
        }
    }

    private void readBuds6Controls(int start, int end) {
        if (mClosed || !mBuds6) return;
        try {
            int[] types = Arrays.stream(FEATURE_CONFIGS, start, end).distinct().toArray();
            Object param = newParam("GetDeviceConfigParam", int[].class, types);
            int version = mControlVersion;
            send(243, param, reply -> {
                for (int feature = start; feature < end; feature++) {
                    if (feature != mRequestedFeature && mFeatureVersions[feature] <= version) {
                        updateFeature(feature, readFeatureValue(reply, feature));
                    }
                }
            });
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Log.w(TAG, "Could not query Buds 6 controls", e);
        }
    }

    @Override
    public void setMode(int mode) {
        if (mClosed) return;
        if (isWriting() || mConfigType < 0 || mMode < 0 || mode < 0 || mode > 2
                || (mModeMask & (1 << mode)) == 0 || mode == mMode) {
            publishMode();
            return;
        }
        mFeatureVersions[FEATURE_ANC_STRENGTH] = ++mControlVersion;
        mRequestedMode = mode;
        mModeError = false;
        mHandler.removeCallbacks(mPoll);
        publishMode();
        if (!mReading) writePendingSetting();
    }

    @Override
    public void setFeature(int feature, int value) {
        if (mClosed || feature < 0 || feature >= mFeatures.length) return;
        if (isWriting() || mFeatures[feature] < 0 || value == mFeatures[feature]
                || !isFeatureValueValid(feature, value) || !canChangeFeature(feature)) {
            publishFeature(feature);
            return;
        }
        mFeatureVersions[feature] = ++mControlVersion;
        if (isEqualizerBand(feature) || feature == FEATURE_SOUND_PRESET) {
            Arrays.fill(mFeatureVersions, FEATURE_FIRST_EQ_BAND, FEATURE_END_EQ_BAND,
                    mControlVersion);
        }
        if (feature == FEATURE_SPATIAL) {
            mFeatureVersions[FEATURE_SPATIAL_SCENE] = mControlVersion;
        }
        mRequestedFeature = feature;
        mRequestedValue = value;
        mFeatureErrors[feature] = false;
        mHandler.removeCallbacks(mPoll);
        publishFeature(feature);
        if (!mReading) writePendingSetting();
    }

    private boolean isWriting() {
        return mRequestedMode >= 0 || mRequestedFeature >= 0 || mRequestedName != null;
    }

    private void writePendingSetting() {
        if (mRequestedName != null) {
            writeName();
            return;
        }
        if (mRequestedFeature < 0) {
            writeMode();
            return;
        }
        mConfirmAttempts = MODE_CONFIRM_ATTEMPTS;
        try {
            boolean autoPlay = mRequestedFeature == FEATURE_AUTO_PLAY;
            Object param = autoPlay
                    ? newParam("SetTargetInfoParam", byte[].class,
                            new byte[] {2, SET_TARGET_AUTO_PLAY, (byte) (1 - mRequestedValue)})
                    : newConfigParam(configWriteType(mRequestedFeature),
                            encodeFeatureValue(mRequestedFeature, mRequestedValue));
            send(autoPlay ? 8 : 242, param,
                    response -> mHandler.postDelayed(mConfirm, MODE_CONFIRM_INTERVAL_MS));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Log.w(TAG, "Could not change earbud feature", e);
            finishFeatureWrite(true);
        }
    }

    private static int configWriteType(int feature) {
        if (feature == FEATURE_SPATIAL) return 29;
        if (feature >= FIRST_CASE_SOUND) return CASE_SOUND_WRITE;
        return FEATURE_CONFIGS[feature];
    }

    private boolean canChangeFeature(int feature) {
        if (feature >= FIRST_CASE_SOUND) return mBothBudsCharging;
        if (feature == FEATURE_AUTO_ANC || feature == FEATURE_ANC_STRENGTH) {
            return mMode == 1 && (feature != FEATURE_ANC_STRENGTH
                    || mFeatures[FEATURE_AUTO_ANC] == 0);
        }
        if (feature == FEATURE_SPATIAL_SCENE) return mFeatures[FEATURE_SPATIAL] == 1;
        return !isEqualizerBand(feature)
                || (mEqualizer != null && mFeatures[FEATURE_SOUND_PRESET] == 0x0a);
    }

    private static boolean isGesture(int feature) {
        return feature >= FEATURE_FIRST_GESTURE && feature < FEATURE_FIRST_EQ_BAND;
    }

    private static boolean isEqualizerBand(int feature) {
        return feature >= FEATURE_FIRST_EQ_BAND && feature < FEATURE_END_EQ_BAND;
    }

    private byte[] encodeFeatureValue(int feature, int value) {
        if (feature >= FIRST_CASE_SOUND) {
            boolean volume = feature >= FIRST_CASE_VOLUME;
            int event = feature - (volume ? FIRST_CASE_VOLUME : FIRST_CASE_SOUND);
            return new byte[] {(byte) (volume ? 1 : 0), (byte) event, (byte) value};
        }
        if (isEqualizerBand(feature)) {
            byte[] data = mEqualizer.clone();
            System.arraycopy(EQ_SAVE_HEADER, 0, data, 0, EQ_SAVE_HEADER.length);
            int gain = value - 4;
            data[EQ_SAVE_HEADER.length + (feature - FEATURE_FIRST_EQ_BAND) * 3 + 2] =
                    (byte) (gain < 0 ? 0x80 - gain : gain);
            return data;
        }
        if (isGesture(feature)) {
            int index = feature - FEATURE_FIRST_GESTURE;
            return new byte[] {(byte) GESTURES[index / 2],
                    (byte) (index % 2 == 0 ? value : 0xff),
                    (byte) (index % 2 == 1 ? value : 0xff)};
        }
        return switch (feature) {
            case FEATURE_ANC_STRENGTH -> new byte[] {1, (byte) value};
            // Preserve the DSP source and head tracking flags reported by the headset.
            case FEATURE_SPATIAL -> new byte[] {(byte) ((mSpatialConfig & ~1) | value)};
            case FEATURE_SPATIAL_SCENE -> new byte[] {1, (byte) value};
            default -> new byte[] {(byte) value};
        };
    }

    private Object newConfig(int type, byte[] value) throws ReflectiveOperationException {
        return mConfigClass.getConstructor(int.class, int.class, byte[].class)
                .newInstance(value.length + 2, type, value);
    }

    private Object newConfigParam(int type, byte[] value) throws ReflectiveOperationException {
        Object configs = Array.newInstance(mConfigClass, 1);
        Array.set(configs, 0, newConfig(type, value));
        return newParam("SetDeviceConfigParam", configs.getClass(), configs);
    }

    private void writeMode() {
        int mode = mRequestedMode;
        mWriteModeVersion = mModeVersion;
        mConfirmAttempts = MODE_CONFIRM_ATTEMPTS;
        try {
            Object param;
            int opcode;
            if (mConfigType == 0) {
                param =
                        newParam(
                                "SetTargetInfoParam", byte[].class, new byte[] {2, 4, (byte) mode});
                opcode = 8;
            } else {
                param = newConfigParam(mConfigType, new byte[] {(byte) mode, mLevels[mode]});
                opcode = 242;
            }
            send(
                    opcode,
                    param,
                    response -> mHandler.postDelayed(mConfirm, MODE_CONFIRM_INTERVAL_MS));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Log.w(TAG, "Could not request earbud noise mode", e);
            finishWrite(true);
        }
    }

    private void readMode(boolean confirming) {
        if (mClosed || mReading || mConfigType < 0) return;
        mHandler.removeCallbacks(mPoll);
        mReading = true;
        int version = mModeVersion;
        try {
            send(
                    GET_DEVICE_RUN_INFO,
                    newParam("GetDeviceRunInfoParam", int.class, -1),
                    response -> finishRead(readRunInfo(response), version, confirming));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Log.w(TAG, "Could not query running noise mode", e);
            finishRead(null, version, confirming);
        }
    }

    private void finishRead(byte[] raw, int version, boolean confirming) {
        mReading = false;
        int mode = parseByteAttribute(raw, 9, 2);
        if (mode >= 0 && version == mModeVersion) recordMode(mode);
        int rawAutoPlay = parseByteAttribute(raw, RUN_INFO_AUTO_PLAY, 1);
        int autoPlay = rawAutoPlay >= 0 ? 1 - rawAutoPlay : -1;
        updateFeature(FEATURE_AUTO_PLAY, autoPlay);
        if (confirming && mRequestedFeature == FEATURE_AUTO_PLAY) {
            confirmFeatureValue(autoPlay);
        } else if (confirming) {
            // A config read or ACK alone can precede the DSP's actual mode change.
            boolean fresh = mode >= 0 || mModeVersion != mWriteModeVersion;
            boolean confirmed = fresh && mMode == mRequestedMode;
            if (confirmed || --mConfirmAttempts == 0) {
                finishWrite(!confirmed);
            } else {
                mHandler.postDelayed(mConfirm, MODE_CONFIRM_INTERVAL_MS);
            }
        } else if (isWriting()) {
            writePendingSetting();
        } else {
            publishMode();
            scheduleRead();
        }
    }

    private void confirmWrite() {
        if (mClosed || !isWriting()) return;
        if (mRequestedFeature <= FEATURE_AUTO_PLAY) {
            readMode(true);
            return;
        }
        int feature = mRequestedFeature;
        try {
            Object param = newParam("GetDeviceConfigParam", int[].class,
                    new int[] {FEATURE_CONFIGS[feature]});
            send(243, param, response -> {
                int value = readFeatureValue(response, feature);
                for (int other = FEATURE_FIRST_GESTURE; other < FEATURE_CONFIGS.length; other++) {
                    if (other != feature && FEATURE_CONFIGS[other] == FEATURE_CONFIGS[feature]) {
                        updateFeature(other, readFeatureValue(response, other));
                    }
                }
                confirmFeatureValue(value);
            });
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Log.w(TAG, "Could not confirm earbud feature", e);
            confirmFeatureValue(-1);
        }
    }

    private void confirmFeatureValue(int value) {
        int feature = mRequestedFeature;
        if (feature < 0) return;
        updateFeature(feature, value);
        boolean confirmed = value == mRequestedValue;
        if (confirmed || --mConfirmAttempts == 0) {
            finishFeatureWrite(!confirmed);
        } else {
            mHandler.postDelayed(mConfirm, MODE_CONFIRM_INTERVAL_MS);
        }
    }

    private void finishFeatureWrite(boolean error) {
        int feature = mRequestedFeature;
        mRequestedFeature = -1;
        mFeatureErrors[feature] = error;
        publishFeature(feature);
        publishMode();
        scheduleRead();
        if (!error && feature == FEATURE_SOUND_PRESET && mFeatures[feature] == 0x0a) {
            readBuds6Controls(FEATURE_FIRST_EQ_BAND, FEATURE_END_EQ_BAND);
        }
    }

    private void finishWrite(boolean error) {
        if (error) {
            Log.w(TAG, "Noise mode " + mRequestedMode + " unconfirmed, running mode is " + mMode);
        }
        mRequestedMode = -1;
        mModeError = error;
        publishMode();
        scheduleRead();
        if (!error && mMode == 1) {
            readBuds6Controls(FEATURE_AUTO_ANC, FEATURE_ANC_STRENGTH + 1);
        }
    }

    private void scheduleRead() {
        if (mClosed) return;
        mHandler.removeCallbacks(mPoll);
        mHandler.postDelayed(mPoll, 3000);
    }

    private boolean readLevelConfig(Object response) {
        if (response == null) return false;
        try {
            Object configs = call(response, "getConfigs", NONE);
            if (configs == null) return false;
            for (int i = 0; i < Array.getLength(configs); i++) {
                Object config = Array.get(configs, i);
                if ((Integer) call(config, "getType", NONE) != ANC_CONFIG) continue;
                byte[] value = (byte[]) call(config, "getValue", NONE);
                return value != null && value.length == 2 && rememberLevel(value[0], value[1]);
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w(TAG, "Invalid ANC configuration", e);
        }
        return false;
    }

    private boolean rememberLevel(int mode, byte level) {
        if (mode < 0 || mode >= mLevels.length) return false;
        mLevels[mode] = level;
        if (mode == 1 && mBuds6 && !isWriting()) {
            updateFeature(FEATURE_ANC_STRENGTH, level & 0xff);
        }
        if (mode == 2) mModeMask |= 1 << mode;
        return true;
    }

    private byte[] readRunInfo(Object response) {
        if (response == null) return null;
        try {
            return (byte[]) call(response, "getRawData", NONE);
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w(TAG, "Invalid earbud run information", e);
            return null;
        }
    }

    private static int parseByteAttribute(byte[] raw, int attribute, int maxValue) {
        if (raw == null) return -1;
        for (int offset = 0; offset < raw.length; ) {
            int size = raw[offset] & 0xff;
            if (size < 1 || offset + size + 1 > raw.length) return -1;
            // The SDK getters default to off even if the ANC field is missing.
            if (size == 2 && (raw[offset + 1] & 0xff) == attribute) {
                int mode = raw[offset + 2] & 0xff;
                return mode <= maxValue ? mode : -1;
            }
            offset += size + 1;
        }
        return -1;
    }

    private void recordMode(int mode) {
        if (mMode != mode) mModeError = false;
        mMode = mode;
        // Some MMA earbuds only offer ANC on/off. A real transparency report expands the mask.
        mModeMask |= MODE_OFF_AND_ANC | (1 << mode);
    }

    private void publishMode() {
        mCallback.onState(mMode, mModeMask, mRequestedMode >= 0, mModeError);
    }

    private boolean supportsFeature(int feature) {
        return feature < FEATURE_AUTO_ANC || mBuds6;
    }

    private boolean hasFeatureConfig(int type) {
        for (int feature = 1; feature < FEATURE_CONFIGS.length; feature++) {
            if (FEATURE_CONFIGS[feature] == type && supportsFeature(feature)) return true;
        }
        return false;
    }

    private int decodeFeatureValue(int feature, byte[] data) {
        if (data == null) return -1;
        if (feature >= FIRST_CASE_SOUND) return readCaseSoundValue(feature, data);
        if (isEqualizerBand(feature)) {
            return readEqualizerBand(data, feature - FEATURE_FIRST_EQ_BAND);
        }
        if (isGesture(feature)) {
            if (data.length % 3 != 0) return -1;
            int index = feature - FEATURE_FIRST_GESTURE;
            for (int i = 0; i < data.length; i += 3) {
                if ((data[i] & 0xff) == GESTURES[index / 2]) {
                    int value = data[i + 1 + index % 2] & 0xff;
                    return value <= 0x0d ? value : -1;
                }
            }
            return -1;
        }
        if (feature == FEATURE_ANC_STRENGTH) {
            if (data.length != 2 || data[0] != 1) return -1;
            mLevels[1] = data[1];
            return data[1] & 0xff;
        }
        if (feature == FEATURE_SPATIAL_SCENE) {
            if (data.length != 2) return -1;
            if (data[0] == 0) return 0;
            return data[0] == 1 ? data[1] & 0xff : -1;
        }
        if (data.length != 1) return -1;
        int value = data[0] & 0xff;
        if (feature == FEATURE_SPATIAL) {
            if ((value & 2) == 0) return -1;
            mSpatialConfig = value;
            return value & 1;
        }
        return value;
    }

    private int readEqualizerBand(byte[] data, int band) {
        int headerLength = EQ_SAVE_HEADER.length;
        if (data.length != headerLength + 3 * EQ_FREQUENCIES.length
                || data[headerLength - 1] != EQ_FREQUENCIES.length) return -1;
        int[] gains = new int[EQ_FREQUENCIES.length];
        for (int i = 0; i < EQ_FREQUENCIES.length; i++) {
            int offset = headerLength + i * 3;
            int frequency = ((data[offset] & 0xff) << 8) | (data[offset + 1] & 0xff);
            int gain = data[offset + 2] & 0xff;
            if ((gain & 0x80) != 0) gain = -(gain & 0x7f);
            if (frequency != EQ_FREQUENCIES[i] || gain < -4 || gain > 4) return -1;
            gains[i] = gain;
        }
        mEqualizer = data.clone();
        return gains[band] + 4;
    }

    private int readCaseSoundValue(int feature, byte[] data) {
        if (data.length % 4 != 0) return -1;
        boolean volume = feature >= FIRST_CASE_VOLUME;
        int event = feature - (volume ? FIRST_CASE_VOLUME : FIRST_CASE_SOUND);
        for (int offset = 0; offset < data.length; offset += 4) {
            if ((data[offset] & 0xff) != event) continue;
            if (volume) {
                int maximum = Math.min(data[offset + 3] & 0xff, 5);
                if (maximum != mCaseVolumeMax[event]) {
                    mCaseVolumeMax[event] = maximum;
                    publishInfo();
                }
            }
            return data[offset + (volume ? 2 : 1)] & 0xff;
        }
        return -1;
    }

    private boolean isFeatureValueValid(int feature, int value) {
        if (feature >= FIRST_CASE_VOLUME) {
            int maximum = mCaseVolumeMax[feature - FIRST_CASE_VOLUME];
            return maximum > 0 && value >= 0 && value <= maximum;
        }
        if (feature >= FIRST_CASE_SOUND) {
            int upper = (feature - FIRST_CASE_SOUND + 1) * 3;
            return value == 0 || (value > upper - 3 && value <= upper);
        }
        if (isEqualizerBand(feature)) return value >= 0 && value <= 8;
        if (isGesture(feature)) {
            return switch ((feature - FEATURE_FIRST_GESTURE) / 2) {
                case 0, 1, 2 -> (value >= 1 && value <= 5) || value == 8;
                case 3 -> value == 6 || value == 8;
                case 4 -> value == 8 || value == 11 || value == 13;
                default -> false;
            };
        }
        return switch (feature) {
            case FEATURE_ANC_STRENGTH -> value == 0 || value == 2;
            case FEATURE_SOUND_PRESET -> switch (value) {
                case 0x15, 0x0e, 0x0f, 0x0d, 0x01, 0x06, 0x0a -> true;
                default -> false;
            };
            case FEATURE_SPATIAL_SCENE -> value == 2 || value == 3;
            default -> value == 0 || value == 1;
        };
    }

    private int readFeatureValue(Object response, int feature) {
        return decodeFeatureValue(feature, readConfigValue(response, FEATURE_CONFIGS[feature]));
    }

    private byte[] readConfigValue(Object response, int type) {
        if (response == null) return null;
        try {
            Object configs = call(response, "getConfigs", NONE);
            if (configs == null) return null;
            for (int i = 0; i < Array.getLength(configs); i++) {
                Object config = Array.get(configs, i);
                if ((Integer) call(config, "getType", NONE) == type) {
                    return (byte[]) call(config, "getValue", NONE);
                }
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w(TAG, "Invalid earbud configuration", e);
        }
        return null;
    }

    private void updateFeature(int feature, int value) {
        if (!supportsFeature(feature) || mFeatures[feature] == value) return;
        boolean currentValueValid = (isGesture(feature) && value >= 0 && value <= 0x0d)
                || (feature == FEATURE_SPATIAL_SCENE && value == 0)
                || isFeatureValueValid(feature, value);
        if (!currentValueValid) return;
        mFeatures[feature] = value;
        mFeatureErrors[feature] = false;
        publishFeature(feature);
    }

    private void publishFeature(int feature) {
        mFeatureCallback.onFeature(feature, mFeatures[feature],
                mRequestedFeature == feature, mFeatureErrors[feature]);
    }

    private void send(int opcode, Object param, Consumer<Object> result)
            throws ReflectiveOperationException {
        Object command =
                call(
                        mEngine,
                        "createCmdByType",
                        new Class<?>[] {mDeviceClass, int.class, mParamClass},
                        mDevice,
                        opcode,
                        param);
        boolean[] completed = {false};
        Runnable deadline =
                () -> {
                    if (!mClosed && !completed[0]) {
                        completed[0] = true;
                        result.accept(null);
                    }
                };
        Object callback =
                proxy(
                        mCallbackClass,
                        (name, args) -> {
                            if (mClosed || completed[0]) return;
                            completed[0] = true;
                            mHandler.removeCallbacks(deadline);
                            Object response = null;
                            if (name.equals("onCommandResponse")) {
                                try {
                                    Object reply = args[1];
                                    if ((Integer) call(reply, "getStatus", NONE) == 0) {
                                        response = call(reply, "getResponse", NONE);
                                        if (response == null) response = reply;
                                    }
                                } catch (ReflectiveOperationException | RuntimeException e) {
                                    Log.w(TAG, "Invalid command reply", e);
                                }
                            }
                            result.accept(response);
                        });
        call(
                mEngine,
                "sendCmdAsync",
                new Class<?>[] {mDeviceClass, mCommandClass, int.class, mCallbackClass},
                mDevice,
                command,
                2000,
                callback);
        mHandler.postDelayed(deadline, 8000);
    }

    private void failConnection() {
        if (mClosed) return;
        clearBattery();
        mCallback.onState(-1, 0, false, true);
        for (int feature = 0; feature < mFeatures.length; feature++) {
            mFeatureCallback.onFeature(feature, -1, false, false);
        }
        if (mAfterRingClose != null) finishRingClose();
        else close();
    }

    @Override
    public void close() {
        if (mClosed) return;
        mClosed = true;
        stopBleScan();
        mHandler.removeCallbacks(mPoll);
        mHandler.removeCallbacks(mConfirm);
        mHandler.removeCallbacks(mBatteryPoll);
        mHandler.removeCallbacks(mBatteryExpiry);
        mHandler.removeCallbacks(mConnectTimeout);
        mHandler.removeCallbacks(mRenameTimeout);
        mHandler.removeCallbacks(mWearExpiry);
        mHandler.removeCallbacks(mRingAutoStop);
        mHandler.removeCallbacks(mRingAckTimeout);
        mHandler.removeCallbacks(mRingCloseTimeout);
        try {
            call(mEngine, "removeEventListener", new Class<?>[] {mEventClass}, mListener);
            if (mReceiverRegistered) {
                call(mRouter, "r", new Class<?>[] {BluetoothDevice.class, int.class},
                        mControlDevice, MIUI_ROLE);
                mReceiverRegistered = false;
            }
            if (mDevice != null) {
                // disconnect() also drops A2DP/HFP; release only the control channel.
                call(mEngine, "disconnectChannel", new Class<?>[] {mDeviceClass}, mDevice);
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Log.w(TAG, "Could not release control channel", e);
        }
    }

    private Class<?> type(String name) throws ClassNotFoundException {
        return sLoader.loadClass(name);
    }

    private Object newParam(String name, Class<?> argument, Object value)
            throws ReflectiveOperationException {
        return type(SDK + "protocol.rcsp.param." + name)
                .getConstructor(argument)
                .newInstance(value);
    }

    private static Object call(Object target, String name, Class<?>[] parameters, Object... args)
            throws ReflectiveOperationException {
        return target.getClass().getMethod(name, parameters).invoke(target, args);
    }

    private interface Event {
        void accept(String name, Object[] arguments);
    }

    private Object proxy(Class<?> contract, Event event) {
        return Proxy.newProxyInstance(
                sLoader,
                new Class<?>[] {contract},
                (object, method, args) -> {
                    if (method.getDeclaringClass() == Object.class) {
                        switch (method.getName()) {
                            case "hashCode":
                                return System.identityHashCode(object);
                            case "equals":
                                return object == args[0];
                            case "toString":
                                return TAG;
                            default:
                                return null;
                        }
                    }
                    mHandler.post(
                            () -> {
                                if (!mClosed) event.accept(method.getName(), args);
                            });
                    return null;
                });
    }
}
