/*
 * Copyright (C) 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.server.display.color;

import android.os.Binder;
import android.os.DeadObjectException;
import android.os.Handler;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.util.Slog;

import com.android.internal.util.Preconditions;

import java.util.NoSuchElementException;

/** Client for the stock Athens DisplayFeature V2 HAL on the internal display. */
final class AthensDisplayFeature {
    private static final String TAG = "AthensDisplayFeature";
    private static final String DESCRIPTOR =
            "vendor.xiaomi.hardware.displayfeature_aidl.IDisplayFeature";
    private static final String CALLBACK_DESCRIPTOR = DESCRIPTOR + "Callback";
    private static final String SERVICE = DESCRIPTOR + "/default";
    private static final int VERSION = 2;
    private static final String HASH = "681f1de4d09a85ec50b1a3678af64ac5dd33d5dd";

    // Transaction IDs and wire types from the stock DisplayFeature V2 stable AIDL interface.
    private static final int REGISTER_CALLBACK = IBinder.FIRST_CALL_TRANSACTION + 1;
    private static final int SET_FEATURE = IBinder.FIRST_CALL_TRANSACTION + 6;
    private static final int UNREGISTER_CALLBACK = IBinder.FIRST_CALL_TRANSACTION + 9;
    private static final int GET_INTERFACE_HASH = IBinder.LAST_CALL_TRANSACTION - 1;
    private static final int GET_INTERFACE_VERSION = IBinder.LAST_CALL_TRANSACTION;
    private static final int DISPLAY_FEATURE_INFO_CHANGED = IBinder.FIRST_CALL_TRANSACTION;
    private static final int COLOR_INTENT_EVENT = 30000;
    private static final int INTERNAL_DISPLAY = 0;
    private static final long RETRY_DELAY_MS = 2_000;

    interface Listener {
        void onDisplayFeatureReady();
        void onDisplayFeatureDisconnected();
        long getColorIntentEpoch();
        void onColorIntent(int renderIntent, long epoch);
    }

    private final Handler mHandler;
    private final Listener mListener;
    private final Runnable mConnect = this::connect;

    // Accessed only on mHandler.
    private ColorCallback mCallback;
    private boolean mStarted;
    private boolean mLoggedConnectFailure;

    AthensDisplayFeature(Handler handler, Listener listener) {
        mHandler = handler;
        mListener = listener;
    }

    void start() {
        mHandler.post(() -> {
            if (mStarted) return;
            mStarted = true;
            connect();
        });
    }

    /** Returns true for a successful Binder reply, or false while disconnected. */
    boolean setFeature(int mode, int value, int cookie) throws RemoteException {
        Preconditions.checkState(mHandler.getLooper().isCurrentThread());
        final ColorCallback callback = mCallback;
        if (callback == null) return false;
        if (!callback.mHal.mBinder.isBinderAlive()) {
            disconnect(callback);
            return false;
        }
        try {
            callback.mHal.setFeature(mode, value, cookie);
            return true;
        } catch (DeadObjectException e) {
            disconnect(callback);
            throw e;
        }
    }

    private void connect() {
        if (mCallback != null) return;
        try {
            final IBinder binder = ServiceManager.checkService(SERVICE);
            if (binder == null) {
                retryConnection();
                return;
            }
            final Hal hal = new Hal(binder);
            if (!hal.matchesStock()) {
                throw new RemoteException("Unexpected DisplayFeature interface");
            }
            final ColorCallback callback = new ColorCallback(hal);
            binder.linkToDeath(callback, 0);
            try {
                hal.registerCallback(callback);
                if (!binder.isBinderAlive()) throw new DeadObjectException();
            } catch (RemoteException | RuntimeException e) {
                unlinkCallback(callback);
                if (binder.isBinderAlive()) {
                    try {
                        hal.unregisterCallback(callback);
                    } catch (RemoteException | RuntimeException cleanupError) {
                        e.addSuppressed(cleanupError);
                    }
                }
                throw e;
            }
            mCallback = callback;
        } catch (RemoteException | RuntimeException e) {
            if (!mLoggedConnectFailure) {
                Slog.w(TAG, "Could not connect to DisplayFeature HAL", e);
                mLoggedConnectFailure = true;
            }
            retryConnection();
            return;
        }
        mLoggedConnectFailure = false;
        mListener.onDisplayFeatureReady();
    }

    private void retryConnection() {
        mHandler.removeCallbacks(mConnect);
        mHandler.postDelayed(mConnect, RETRY_DELAY_MS);
    }

    private void disconnect(ColorCallback callback) {
        if (mCallback != callback) return;
        mCallback = null;
        unlinkCallback(callback);
        retryConnection();
        mListener.onDisplayFeatureDisconnected();
    }

    private static void unlinkCallback(ColorCallback callback) {
        try {
            callback.mHal.mBinder.unlinkToDeath(callback, 0);
        } catch (NoSuchElementException ignored) {
            // The remote Binder can finish dying before the handler processes its notification.
        }
    }

    private final class ColorCallback extends Binder implements IInterface, IBinder.DeathRecipient {
        private final Hal mHal;

        ColorCallback(Hal hal) {
            mHal = hal;
            attachInterface(this, CALLBACK_DESCRIPTOR);
            markVintfStability();
        }

        @Override
        public IBinder asBinder() {
            return this;
        }

        @Override
        public void binderDied() {
            mHandler.post(() -> disconnect(this));
        }

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                throws RemoteException {
            switch (code) {
                case DISPLAY_FEATURE_INFO_CHANGED: {
                    if ((flags & IBinder.FLAG_ONEWAY) == 0) return false;
                    data.enforceInterface(CALLBACK_DESCRIPTOR);
                    if (data.dataAvail() != 2 * Integer.BYTES + 3 * Float.BYTES) return false;
                    final int event = data.readInt();
                    final int value = data.readInt();
                    data.readFloat();
                    data.readFloat();
                    data.readFloat();
                    data.enforceNoDataAvail();
                    if (event == COLOR_INTENT_EVENT) {
                        final long epoch = mListener.getColorIntentEpoch();
                        // The HAL dispatches under its callback lock. Never call back inline.
                        mHandler.post(() -> {
                            if (mCallback == this && mHal.mBinder.isBinderAlive()) {
                                mListener.onColorIntent(value, epoch);
                            }
                        });
                    }
                    return true;
                }
                case GET_INTERFACE_VERSION:
                case GET_INTERFACE_HASH:
                    if (reply == null) return false;
                    data.enforceInterface(CALLBACK_DESCRIPTOR);
                    data.enforceNoDataAvail();
                    reply.writeNoException();
                    if (code == GET_INTERFACE_VERSION) {
                        reply.writeInt(VERSION);
                    } else {
                        reply.writeString(HASH);
                    }
                    return true;
                default:
                    return super.onTransact(code, data, reply, flags);
            }
        }
    }

    private static final class Hal {
        private final IBinder mBinder;

        Hal(IBinder binder) {
            mBinder = binder;
        }

        boolean matchesStock() throws RemoteException {
            return DESCRIPTOR.equals(mBinder.getInterfaceDescriptor())
                    && getInterfaceVersion() == VERSION && HASH.equals(getInterfaceHash());
        }

        private int getInterfaceVersion() throws RemoteException {
            final Parcel data = Parcel.obtain(mBinder);
            final Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                transact(GET_INTERFACE_VERSION, data, reply);
                final int version = reply.readInt();
                reply.enforceNoDataAvail();
                return version;
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        private String getInterfaceHash() throws RemoteException {
            final Parcel data = Parcel.obtain(mBinder);
            final Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                transact(GET_INTERFACE_HASH, data, reply);
                final String hash = reply.readString();
                reply.enforceNoDataAvail();
                return hash;
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        void registerCallback(ColorCallback callback) throws RemoteException {
            updateCallback(REGISTER_CALLBACK, callback);
        }

        void unregisterCallback(ColorCallback callback) throws RemoteException {
            updateCallback(UNREGISTER_CALLBACK, callback);
        }

        private void updateCallback(int transaction, ColorCallback callback) throws RemoteException {
            final Parcel data = Parcel.obtain(mBinder);
            final Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                data.writeInt(INTERNAL_DISPLAY);
                data.writeStrongInterface(callback);
                transact(transaction, data, reply);
                reply.enforceNoDataAvail();
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        void setFeature(int mode, int value, int cookie) throws RemoteException {
            final Parcel data = Parcel.obtain(mBinder);
            final Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                data.writeInt(INTERNAL_DISPLAY);
                data.writeInt(mode);
                data.writeInt(value);
                data.writeInt(cookie);
                transact(SET_FEATURE, data, reply);
                reply.enforceNoDataAvail();
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        private void transact(int transaction, Parcel data, Parcel reply) throws RemoteException {
            if (!mBinder.transact(transaction, data, reply, 0)) {
                throw new RemoteException("Unsupported DisplayFeature transaction " + transaction);
            }
            reply.readException();
        }
    }
}
