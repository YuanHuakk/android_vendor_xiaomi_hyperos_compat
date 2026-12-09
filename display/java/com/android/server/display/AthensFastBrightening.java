// SPDX-License-Identifier: Apache-2.0
package com.android.server.display;

import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;

import com.android.server.display.AutomaticBrightnessController.Clock;

/** Athens 406 brightening windows after ALS enable and a NonUi pocket exit. */
final class AthensFastBrightening implements SensorEventListener {
    private static final int TYPE_NON_UI = 33171027;
    private static final long ENABLE_WINDOW_MS = 3000;
    private static final long POCKET_EXIT_WINDOW_MS = 2000;
    private static final float MIN_LUX_INCREASE = 20f;
    private static final float MIN_RELATIVE_INCREASE = 0.6f;

    private final SensorManager mSensors;
    private final Handler mHandler;
    private final Clock mClock;
    private final Sensor mNonUi;
    private boolean mRegistered;
    private boolean mInPocket;
    private long mPocketExitUptime = -1;

    AthensFastBrightening(SensorManager sensors, Handler handler, Clock clock) {
        mSensors = sensors;
        mHandler = handler;
        mClock = clock;
        Sensor sensor = sensors.getDefaultSensor(TYPE_NON_UI);
        mNonUi = sensor != null ? sensor : sensors.getDefaultSensor(TYPE_NON_UI, true);
    }

    void start() {
        if (mNonUi != null) {
            mRegistered = mSensors.registerListener(this, mNonUi,
                    SensorManager.SENSOR_DELAY_NORMAL, mHandler);
        }
    }

    void stop() {
        if (mRegistered) mSensors.unregisterListener(this);
        mRegistered = false;
        mInPocket = false;
        mPocketExitUptime = -1;
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (!mRegistered) return;
        final boolean inPocket = event.values[0] != 0f;
        if (mInPocket && !inPocket) mPocketExitUptime = mClock.uptimeMillis();
        mInPocket = inPocket;
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {}

    boolean shouldSkipDebounce(long enabledUptime, float sample, float ambient, float threshold) {
        final long now = mClock.uptimeMillis();
        return (now <= enabledUptime + ENABLE_WINDOW_MS
                || (mPocketExitUptime >= 0 && now <= mPocketExitUptime + POCKET_EXIT_WINDOW_MS))
                && Float.isFinite(sample) && sample >= threshold
                && sample >= ambient + MIN_LUX_INCREASE
                && sample >= ambient + ambient * MIN_RELATIVE_INCREASE;
    }
}
