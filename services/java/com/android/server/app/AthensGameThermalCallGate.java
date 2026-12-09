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
package com.android.server.app;

import static android.telephony.TelephonyManager.CALL_STATE_IDLE;
import static android.telephony.TelephonyManager.CALL_STATE_OFFHOOK;
import static android.telephony.TelephonyManager.CALL_STATE_RINGING;

import android.annotation.Nullable;
import android.content.Context;
import android.os.IBinder;
import android.os.ServiceManager;
import android.telecom.service.TelecomServiceInitializer;
import android.telephony.TelephonyManager;

/** Tracks the protected global phone state without treating an unavailable Telecom as idle. */
final class AthensGameThermalCallGate {
    private static final int UNKNOWN = -1;

    private final Context mContext;
    private int mState = UNKNOWN;
    private long mBroadcastGeneration;
    @Nullable private IBinder mTelecom;

    AthensGameThermalCallGate(Context context) {
        mContext = context;
    }

    synchronized void onPhoneStateChanged(@Nullable String state) {
        final int next;
        if (TelephonyManager.EXTRA_STATE_IDLE.equals(state)) {
            next = CALL_STATE_IDLE;
        } else if (TelephonyManager.EXTRA_STATE_OFFHOOK.equals(state)) {
            next = CALL_STATE_OFFHOOK;
        } else if (TelephonyManager.EXTRA_STATE_RINGING.equals(state)) {
            next = CALL_STATE_RINGING;
        } else {
            next = UNKNOWN;
        }
        // An event can repeat the current state and still invalidate an in-flight query.
        ++mBroadcastGeneration;
        mState = mergePhoneState(mState, next);
    }

    synchronized boolean isOrdinary() {
        return mState == CALL_STATE_IDLE && mTelecom != null && mTelecom.isBinderAlive();
    }

    /** Only the controller's independent IO worker performs the Telecom Binder call. */
    boolean refresh() {
        final long snapshotGeneration;
        synchronized (this) {
            snapshotGeneration = mBroadcastGeneration;
        }

        IBinder binder = null;
        int state = UNKNOWN;
        try {
            final IBinder connection = ServiceManager.checkService(Context.TELECOM_SERVICE);
            if (connection != null && connection.isBinderAlive()) {
                final int queriedState = TelecomServiceInitializer.getCallStateOrThrow(
                        mContext, connection);
                if (connection == ServiceManager.checkService(Context.TELECOM_SERVICE)) {
                    state = queriedState;
                    binder = connection;
                }
            }
        } catch (RuntimeException | NoSuchMethodError
                | NoClassDefFoundError unavailable) {
            // TelecomManager.getCallState() masks a dead backend as idle.
        }

        synchronized (this) {
            if (snapshotGeneration != mBroadcastGeneration) {
                return false;
            }
            if (binder != mTelecom && mState != CALL_STATE_OFFHOOK) {
                mState = UNKNOWN;
            }
            mState = mergePhoneState(mState, state);
            mTelecom = binder;
            return isOrdinary();
        }
    }

    private static int mergePhoneState(int previous, int next) {
        if (next == CALL_STATE_OFFHOOK || next == CALL_STATE_IDLE) return next;
        // A new incoming call may make Telecom report RINGING during an existing call.
        if (previous == CALL_STATE_OFFHOOK) return previous;
        if (next == CALL_STATE_RINGING) return next;
        return UNKNOWN;
    }
}
