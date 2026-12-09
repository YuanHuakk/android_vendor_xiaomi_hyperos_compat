/* SPDX-License-Identifier: Apache-2.0 */
package com.xiaomi.bluetooth.earbuds;

// Uses the 406 initialization and control packets, independently of the MMA SDK.
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import android.os.Handler;
import android.util.Log;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BiConsumer;

final class AirPodsBackend implements EarbudsBackend {
    interface Callback {
        void onState(int mode, int modeMask, boolean busy, boolean error);
    }

    private static final String TAG = "AthensAirPods";
    private static final Set<String> ANC_MODELS =
            Set.of("1B20", "0E20", "1420", "2420", "2720", "0A20", "1F20");
    private static final Set<String> BATTERY_ONLY_MODELS = Set.of("0220", "0F20", "1320", "1920");
    private static final byte[] CONTROL = {4, 0, 4, 0, 9, 0};
    private static final byte[] BATTERY = {4, 0, 4, 0, 4, 0};
    private static final int BATTERY_UNKNOWN = BluetoothDevice.BATTERY_LEVEL_UNKNOWN;
    private static final byte[][] INITIALIZATION = {
        {0, 0, 4, 0, 1, 0, 2, 0, 0, 0, 0, 0, 0, 0, 0, 0},
        {4, 0, 4, 0, 15, 0, -1, -1, -2, -1},
        {4, 0, 4, 0, 15, 0, -1, -1, -1, -1},
        {4, 0, 4, 0, 9, 0, 0x34, 1, 0, 0, 0},
    };

    private final Handler mHandler;
    private final Callback mCallback;
    private final BiConsumer<int[], Integer> mBatteryCallback;
    private final boolean mSupportsAnc;
    private final Object mSocketLock = new Object();
    private final ExecutorService mWriter =
            Executors.newSingleThreadExecutor(
                    r -> {
                        Thread thread = new Thread(r, "AthensAirPodsWrite");
                        thread.setDaemon(true);
                        return thread;
                    });
    private BluetoothSocket mSocket;
    private Thread mReader;
    private volatile boolean mClosed;
    private int mMode = -1;
    private int mMask = 7;
    private int mRequestedMode = -1;
    private final Runnable mConnectionTimeout = () -> disconnected(null);
    private final Runnable mWriteTimeout = this::onWriteTimeout;

    AirPodsBackend(Handler handler, int productId, Callback callback,
            BiConsumer<int[], Integer> batteryCallback) {
        mHandler = handler;
        mCallback = callback;
        mBatteryCallback = batteryCallback;
        mSupportsAnc = ANC_MODELS.contains(modelCode(productId));
    }

    private void onWriteTimeout() {
        if (!mClosed && mRequestedMode >= 0) {
            mRequestedMode = -1;
            mCallback.onState(mMode, mMask, false, true);
        }
    }

    static boolean supportsControl(int productId) {
        String code = modelCode(productId);
        return ANC_MODELS.contains(code) || BATTERY_ONLY_MODELS.contains(code);
    }

    private static String modelCode(int productId) {
        // DIP provides a numeric ID; the 406 model table uses its little-endian bytes.
        return String.format(Locale.ROOT, "%02X%02X", productId & 0xff, (productId >>> 8) & 0xff);
    }

    @Override
    public void connect(BluetoothDevice device) {
        mHandler.postDelayed(mConnectionTimeout, 5000);
        mReader = new Thread(() -> readConnection(device), "AthensAirPodsRead");
        mReader.setDaemon(true);
        mReader.start();
    }

    private void readConnection(BluetoothDevice device) {
        try {
            BluetoothSocket socket = device.createL2capSocket(0x1001);
            socket.setL2capBasicMode(true);
            synchronized (mSocketLock) {
                if (mClosed) {
                    socket.close();
                    return;
                }
                mSocket = socket;
            }
            socket.connect();
            mHandler.post(
                    () -> {
                        if (mClosed) return;
                        mHandler.removeCallbacks(mConnectionTimeout);
                        // Wait for a real ANC or component-battery notification.
                        mHandler.postDelayed(mConnectionTimeout, 8000);
                        initialize();
                    });
            InputStream input = socket.getInputStream();
            byte[] chunk = new byte[4096];
            byte[] pending = new byte[0];
            while (!mClosed) {
                int size = input.read(chunk);
                if (size < 0) throw new IOException("Control channel ended");
                if (size == 0) continue;
                int oldSize = pending.length;
                pending = Arrays.copyOf(pending, oldSize + size);
                System.arraycopy(chunk, 0, pending, oldSize, size);
                int consumed = 0;
                for (int i = 0; i + CONTROL.length <= pending.length; ) {
                    if (matchesHeader(pending, i, CONTROL)) {
                        if (i + 11 > pending.length) break;
                        if (mSupportsAnc && (pending[i + 6] & 0xff) == 0x0d) {
                            int raw = pending[i + 7] & 0xff;
                            if (raw >= 1 && raw <= 4) {
                                mHandler.post(() -> onMode(raw - 1));
                            }
                        }
                        i += 11;
                    } else if (matchesHeader(pending, i, BATTERY)) {
                        if (i + 7 > pending.length) break;
                        int parts = pending[i + 6] & 0xff;
                        if (parts < 1 || parts > 3) {
                            consumed = ++i;
                            continue;
                        }
                        int end = i + 7 + parts * 5;
                        if (end > pending.length) break;
                        readBattery(pending, i + 7, end);
                        i = end;
                    } else {
                        i++;
                    }
                    consumed = i;
                }
                pending = Arrays.copyOfRange(pending, consumed, pending.length);
            }
        } catch (IOException | RuntimeException e) {
            mHandler.post(() -> disconnected(e));
        }
    }

    private static boolean matchesHeader(byte[] bytes, int offset, byte[] header) {
        for (int i = 0; i < header.length; i++) {
            if (bytes[offset + i] != header[i]) return false;
        }
        return true;
    }

    private void readBattery(byte[] bytes, int start, int end) {
        boolean singleBattery = end - start == 5 && bytes[start] == 1;
        int[] levels = singleBattery
                ? new int[] {BATTERY_UNKNOWN}
                : new int[] {BATTERY_UNKNOWN, BATTERY_UNKNOWN, BATTERY_UNKNOWN};
        int chargingMask = 0;
        for (int i = start; i < end; i += 5) {
            int index = switch (bytes[i] & 0xff) {
                case 1 -> singleBattery ? 0 : -1;
                case 4 -> 0; // Left
                case 2 -> 1; // Right
                case 8 -> 2; // Case
                default -> -1;
            };
            if (index < 0) continue;
            int level = bytes[i + 2] & 0xff;
            int status = bytes[i + 3] & 0xff;
            if (level > 100 || (status != 1 && status != 2)) continue;
            levels[index] = level;
            if (status == 1) chargingMask |= 1 << index;
        }
        int charging = chargingMask;
        mHandler.post(() -> {
            if (mClosed) return;
            if (Arrays.stream(levels).anyMatch(level -> level >= 0)) {
                mHandler.removeCallbacks(mConnectionTimeout);
            }
            mBatteryCallback.accept(levels, charging);
        });
    }

    private void initialize() {
        mWriter.execute(
                () -> {
                    try {
                        for (byte[] packet : INITIALIZATION) {
                            Thread.sleep(100);
                            if (mClosed) return;
                            write(packet);
                        }
                    } catch (IOException | RuntimeException e) {
                        mHandler.post(() -> disconnected(e));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
    }

    private void onMode(int mode) {
        if (mClosed) return;
        mHandler.removeCallbacks(mConnectionTimeout);
        mMode = mode;
        // Adaptive is exposed only after this device actually reports it.
        mMask |= 1 << mode;
        if (mRequestedMode == mode) {
            mRequestedMode = -1;
            mHandler.removeCallbacks(mWriteTimeout);
        }
        mCallback.onState(mMode, mMask, mRequestedMode >= 0, false);
    }

    @Override
    public void setMode(int mode) {
        if (mClosed || !mSupportsAnc) return;
        if (mMode < 0 || mRequestedMode >= 0 || mode < 0 || mode > 3
                || (mMask & (1 << mode)) == 0 || mode == mMode) {
            mCallback.onState(mMode, mMask, mRequestedMode >= 0, false);
            return;
        }
        mRequestedMode = mode;
        mCallback.onState(mMode, mMask, true, false);
        mHandler.postDelayed(mWriteTimeout, 4000);
        byte[] packet = {4, 0, 4, 0, 9, 0, 0x0d, (byte) (mode + 1), 0, 0, 0};
        mWriter.execute(
                () -> {
                    try {
                        if (!mClosed) write(packet);
                    } catch (IOException | RuntimeException e) {
                        mHandler.post(() -> disconnected(e));
                    }
                });
    }

    private void write(byte[] packet) throws IOException {
        BluetoothSocket socket;
        synchronized (mSocketLock) {
            socket = mSocket;
        }
        if (socket == null) throw new IOException("No control socket");
        socket.getOutputStream().write(packet);
        socket.getOutputStream().flush();
    }

    private void disconnected(Exception error) {
        if (mClosed) return;
        if (error != null) Log.w(TAG, "Control connection unavailable", error);
        mCallback.onState(-1, 0, false, true);
        mBatteryCallback.accept(new int[] {BATTERY_UNKNOWN, BATTERY_UNKNOWN, BATTERY_UNKNOWN}, 0);
        close();
    }

    @Override
    public void close() {
        synchronized (mSocketLock) {
            if (mClosed) return;
            mClosed = true;
            if (mSocket != null) {
                try {
                    mSocket.close();
                } catch (IOException e) {
                    Log.w(TAG, "Could not close control socket", e);
                }
                mSocket = null;
            }
        }
        mHandler.removeCallbacks(mConnectionTimeout);
        mHandler.removeCallbacks(mWriteTimeout);
        mWriter.shutdownNow();
        if (mReader != null) mReader.interrupt();
    }
}
