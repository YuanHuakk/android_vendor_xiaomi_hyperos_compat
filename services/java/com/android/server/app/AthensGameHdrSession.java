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

import android.os.Handler;

import java.util.function.BooleanSupplier;

/** Schedules Game HDR transitions and retries failed resets on the owning controller's handler. */
final class AthensGameHdrSession<T> {
    private static final long TRANSITION_DELAY_MS = 400;
    private static final long RESET_RETRY_MS = 1000;
    private static final int MAX_RESET_RETRIES = 3;

    private final Handler mHandler;
    private final Runnable mUpdate;
    private final Runnable mEnable;
    private final BooleanSupplier mReset;
    private T mPending;
    private T mActive;
    private int mResetRetries;

    AthensGameHdrSession(Handler handler, Runnable update, Runnable enable, BooleanSupplier reset) {
        mHandler = handler;
        mUpdate = update;
        mEnable = enable;
        mReset = reset;
    }

    boolean isOccupied() {
        return mPending != null || mActive != null;
    }

    T takePending() {
        T pending = mPending;
        mPending = null;
        return pending;
    }

    T active() {
        return mActive;
    }

    void setActive(T active) {
        mActive = active;
    }

    void clearActive() {
        mActive = null;
        mResetRetries = 0;
    }

    void update(T request) {
        if (request != null && (request.equals(mActive) || request.equals(mPending))) {
            return;
        }

        mHandler.removeCallbacks(mUpdate);
        mHandler.removeCallbacks(mEnable);
        mPending = null;
        if (mActive != null && !mReset.getAsBoolean()) {
            if (mResetRetries++ < MAX_RESET_RETRIES) {
                mHandler.postDelayed(mUpdate, RESET_RETRY_MS);
            }
            return;
        }

        if (request != null) {
            mPending = request;
            mHandler.postDelayed(mEnable, TRANSITION_DELAY_MS);
        }
    }
}
