/* SPDX-License-Identifier: Apache-2.0 */
package com.xiaomi.bluetooth.earbuds;

// Settings binds while a connected, paired device's details page is resumed.
import android.app.Service;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothUuid;
import android.bluetooth.SdpDipRecord;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Message;
import android.os.Messenger;
import android.os.ParcelUuid;
import android.os.RemoteException;
import android.util.Log;

public final class EarbudsService extends Service {
    private static final String TAG = "AthensEarbuds";
    private static final String PERMISSION = "com.xiaomi.bluetooth.permission.CONTROL_EARBUDS";
    // Messenger contract shared with Settings' AthensEarbudsController.
    private static final int OPEN = 1, SET_MODE = 2, CLOSE = 3, STATE = 4, BATTERY = 5;
    private static final int FEATURE_STATE = 6, SET_FEATURE = 7;
    private static final int DEVICE_INFO = 8, RENAME = 9, RING = 10;

    private record OpenRequest(EarbudsService service, Messenger owner, String address) {}

    // The OEM engine is shared across service instances within this process.
    private static boolean sClosingBackend;
    private static OpenRequest sDeferredOpen;

    private Handler mHandler;
    private Messenger mEndpoint;
    private Messenger mOwner;
    private IBinder.DeathRecipient mDeath;
    private boolean mLinked;
    private String mAddress;
    private EarbudsBackend mBackend;
    private BroadcastReceiver mIdentityReceiver;
    private boolean mIdentityRegistered;
    private Runnable mIdentityTimeout;
    private int mSession;

    @Override
    public void onCreate() {
        super.onCreate();
        // The OEM singleton keeps its handlers for this process's lifetime.
        // Socket I/O and authentication are asynchronous inside the SDK.
        mHandler = new Handler(getMainLooper(), this::onMessage);
        mEndpoint = new Messenger(mHandler);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return mEndpoint.getBinder();
    }

    private boolean onMessage(Message message) {
        if (checkPermission(PERMISSION, -1, message.sendingUid) != PackageManager.PERMISSION_GRANTED
                || message.replyTo == null) {
            return true;
        }
        try {
            if (message.what == OPEN) {
                open(message.replyTo, message.getData().getString("address"));
            } else if (message.what == CLOSE && sDeferredOpen != null && sDeferredOpen.service() == this
                    && sDeferredOpen.owner().getBinder().equals(message.replyTo.getBinder())) {
                sDeferredOpen = null;
            } else if (mOwner != null && mOwner.getBinder().equals(message.replyTo.getBinder())) {
                if (message.what == CLOSE) {
                    close();
                } else if (message.what == SET_MODE && mBackend != null) {
                    mBackend.setMode(message.arg1);
                } else if (message.what == SET_FEATURE && mBackend != null) {
                    mBackend.setFeature(message.arg1, message.arg2);
                } else if (message.what == RENAME && mBackend != null) {
                    mBackend.rename(message.getData().getString("name"));
                } else if (message.what == RING && mBackend != null) {
                    mBackend.ring(message.arg1);
                }
            }
        } catch (RuntimeException e) {
            // A vendor SDK failure must not take down the service process and the Bluetooth
            // stack. Report an error state and let the client retry.
            Log.w(TAG, "Earbud request failed", e);
            publish(-1, false, true);
            close();
        }
        return true;
    }

    private boolean hasBluetoothPermissions() {
        return checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT)
                        == PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(android.Manifest.permission.BLUETOOTH_SCAN)
                        == PackageManager.PERMISSION_GRANTED;
    }

    private void open(Messenger owner, String address) {
        close();
        if (sClosingBackend) {
            sDeferredOpen = new OpenRequest(this, owner, address);
            return;
        }
        if (!hasBluetoothPermissions()) {
            Log.w(TAG, "BLUETOOTH_CONNECT/SCAN not granted; earbud controls unavailable");
            return;
        }
        BluetoothManager manager = getSystemService(BluetoothManager.class);
        if (manager == null || manager.getAdapter() == null || !manager.getAdapter().isEnabled())
            return;
        BluetoothDevice device = null;
        try {
            for (BluetoothDevice paired : manager.getAdapter().getBondedDevices()) {
                if (paired.getAddress().equals(address) && paired.isConnected()) {
                    device = paired;
                    break;
                }
            }
        } catch (SecurityException e) {
            Log.w(TAG, "Bluetooth permission revoked; earbud controls unavailable", e);
            return;
        }
        if (device == null) return;
        mOwner = owner;
        mAddress = address;
        IBinder token = owner.getBinder();
        mDeath =
                () ->
                        mHandler.post(
                                () -> {
                                    if (mOwner != null && mOwner.getBinder().equals(token)) close();
                                });
        try {
            token.linkToDeath(mDeath, 0);
            mLinked = true;
            identify(device, mSession);
        } catch (RuntimeException | RemoteException e) {
            Log.w(TAG, "Earbud protocol unavailable", e);
            publish(-1, false, true);
            close();
        }
    }

    private void identify(BluetoothDevice device, int session) {
        mIdentityReceiver =
                new BroadcastReceiver() {
                    @Override
                    public void onReceive(Context context, Intent intent) {
                        if (session != mSession || mIdentityReceiver != this) return;
                        BluetoothDevice source =
                                intent.getParcelableExtra(
                                        BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class);
                        ParcelUuid uuid =
                                intent.getParcelableExtra(
                                        BluetoothDevice.EXTRA_UUID, ParcelUuid.class);
                        if (!device.equals(source) || !BluetoothUuid.DIP.equals(uuid)) return;
                        SdpDipRecord record =
                                intent.getIntExtra(BluetoothDevice.EXTRA_SDP_SEARCH_STATUS, -1) == 0
                                        ? intent.getParcelableExtra(
                                                BluetoothDevice.EXTRA_SDP_RECORD,
                                                SdpDipRecord.class)
                                        : null;
                        if (record != null && !record.getPrimaryRecord()) return;
                        connectBackend(device, record, session);
                    }
                };
        registerReceiver(
                mIdentityReceiver,
                new IntentFilter(BluetoothDevice.ACTION_SDP_RECORD),
                Context.RECEIVER_EXPORTED);
        mIdentityRegistered = true;
        mIdentityTimeout = () -> connectBackend(device, null, session);
        mHandler.postDelayed(mIdentityTimeout, 5000);
        if (!device.sdpSearch(BluetoothUuid.DIP)) connectBackend(device, null, session);
    }

    private void connectBackend(BluetoothDevice device, SdpDipRecord identity, int session) {
        if (session != mSession || mOwner == null) return;
        stopIdentityProbe();
        if (!device.isConnected() || device.getBondState() != BluetoothDevice.BOND_BONDED) {
            publish(-1, false, true);
            return;
        }
        try {
            // SDP's Bluetooth SIG namespace is 1; 0x004c is Apple's SIG vendor ID.
            if (identity != null
                    && identity.getVendorIdSource() == 1
                    && identity.getVendorId() == 0x004c) {
                if (!AirPodsBackend.supportsControl(identity.getProductId())) {
                    publish(-1, false, false);
                    return;
                }
                mBackend =
                        new AirPodsBackend(
                                mHandler,
                                identity.getProductId(),
                                (mode, mask, busy, error) -> {
                                    if (session == mSession) publish(mode, mask, busy, error);
                                },
                                (levels, chargingMask) -> {
                                    if (session == mSession) publishBattery(levels, chargingMask);
                                });
            } else {
                mBackend =
                        new MmaBackend(
                                getApplicationContext(),
                                mHandler,
                                (mode, mask, busy, error) -> {
                                    if (session == mSession) publish(mode, mask, busy, error);
                                },
                                (levels, chargingMask) -> {
                                    if (session == mSession) publishBattery(levels, chargingMask);
                                },
                                (feature, value, busy, error) -> {
                                    if (session == mSession) {
                                        publishFeature(feature, value, busy, error);
                                    }
                                },
                                info -> {
                                    if (session == mSession) reply(DEVICE_INFO, info);
                                });
            }
            mBackend.connect(device);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Log.w(TAG, "Earbud backend unavailable", e);
            publish(-1, false, true);
            close();
        }
    }

    private void stopIdentityProbe() {
        if (mIdentityTimeout != null) {
            mHandler.removeCallbacks(mIdentityTimeout);
            mIdentityTimeout = null;
        }
        if (mIdentityReceiver != null) {
            if (mIdentityRegistered) unregisterReceiver(mIdentityReceiver);
            mIdentityReceiver = null;
            mIdentityRegistered = false;
        }
    }

    private void publish(int mode, boolean busy, boolean error) {
        publish(mode, 0, busy, error);
    }

    private void publish(int mode, int mask, boolean busy, boolean error) {
        Bundle state = new Bundle();
        state.putInt("mode", mode);
        state.putInt("modeMask", mask);
        state.putBoolean("busy", busy);
        state.putBoolean("error", error);
        reply(STATE, state);
    }

    private void publishBattery(int[] levels, int chargingMask) {
        Bundle battery = new Bundle();
        battery.putIntArray("levels", levels);
        battery.putInt("chargingMask", chargingMask);
        reply(BATTERY, battery);
    }

    private void publishFeature(int feature, int value, boolean busy, boolean error) {
        Bundle state = new Bundle();
        state.putInt("feature", feature);
        state.putInt("value", value);
        state.putBoolean("busy", busy);
        state.putBoolean("error", error);
        reply(FEATURE_STATE, state);
    }

    private void reply(int what, Bundle state) {
        if (mOwner == null) return;
        state.putString("address", mAddress);
        Message reply = Message.obtain(null, what);
        reply.setData(state);
        try {
            mOwner.send(reply);
        } catch (RemoteException e) {
            close();
        }
    }

    private void close() {
        ++mSession;
        if (sDeferredOpen != null && sDeferredOpen.service() == this) sDeferredOpen = null;
        stopIdentityProbe();
        if (mOwner != null && mLinked) {
            mOwner.getBinder().unlinkToDeath(mDeath, 0);
        }
        mLinked = false;
        mOwner = null;
        mDeath = null;
        mAddress = null;
        if (mBackend != null) {
            EarbudsBackend backend = mBackend;
            mBackend = null;
            sClosingBackend = true;
            backend.closeAfterStop(() -> {
                sClosingBackend = false;
                OpenRequest request = sDeferredOpen;
                sDeferredOpen = null;
                if (request != null) request.service().open(request.owner(), request.address());
            });
        }
    }

    @Override
    public boolean onUnbind(Intent intent) {
        String address = intent.getStringExtra("address");
        if (address != null && (address.equals(mAddress)
                || (sDeferredOpen != null && sDeferredOpen.service() == this
                        && address.equals(sDeferredOpen.address())))) close();
        return false;
    }

    @Override
    public void onDestroy() {
        close();
        super.onDestroy();
    }
}
