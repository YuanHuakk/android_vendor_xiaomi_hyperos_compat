/*
 * Copyright (C) 2014 The Android Open Source Project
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

package com.android.server.display;

import android.annotation.Nullable;
import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.camera2.CameraManager;
import android.os.Handler;
import android.util.ArraySet;
import android.util.IndentingPrintWriter;

import com.android.server.display.AutomaticBrightnessController.AmbientLightRingBuffer;
import com.android.server.display.AutomaticBrightnessController.Clock;

import java.util.concurrent.TimeUnit;

/** Collects auxiliary light samples and suppresses readings affected by the camera torch. */
final class AthensAssistLightSensor {
    private static final long ASSIST_LIGHT_SENSOR_TORCH_COOLDOWN_MILLIS = 1800;

    private final SensorManager mSensorManager;
    private final Handler mHandler;
    private final Clock mClock;
    private final int mNormalLightSensorRate;
    private final int mAmbientLightHorizonLong;
    private final long mAmbientLightHistoryDuration;
    private final Runnable mOnSamplesChanged;
    private Sensor mAssistLightSensor;
    private AmbientLightRingBuffer mAssistLightRingBuffer;
    private CameraManager mAssistCameraManager;
    private ArraySet<String> mActiveTorchCameraIds;
    private boolean mAssistLightSensorEnabled;
    private boolean mAssistLightSensorRegistered;
    private long mAssistLightSensorEnableTime;
    private long mAssistLightSensorResumeUptime;
    private long mAssistLightSensorValidAfterTime;

    AthensAssistLightSensor(SensorManager sensorManager, Handler handler, Clock clock,
            int normalLightSensorRate, int ambientLightHorizonLong, long ambientLightHistoryDuration,
            Runnable onSamplesChanged) {
        mSensorManager = sensorManager;
        mHandler = handler;
        mClock = clock;
        mNormalLightSensorRate = normalLightSensorRate;
        mAmbientLightHorizonLong = ambientLightHorizonLong;
        mAmbientLightHistoryDuration = ambientLightHistoryDuration;
        mOnSamplesChanged = onSamplesChanged;
    }

    void attach(Context context, Sensor sensor) {
        mAssistLightSensor = sensor;
        mAssistLightRingBuffer = new AmbientLightRingBuffer(
                mNormalLightSensorRate, mAmbientLightHistoryDuration, mClock);
        mAssistCameraManager = context.getSystemService(CameraManager.class);
        mActiveTorchCameraIds = new ArraySet<>();
    }

    void dump(IndentingPrintWriter ipw) {
        ipw.println("mAssistLightSensor=" + mAssistLightSensor);
        ipw.println("mAssistLightSensorRegistered=" + mAssistLightSensorRegistered);
        ipw.println("mAssistLightRingBuffer=" + mAssistLightRingBuffer);
    }

    @Nullable
    AmbientLightRingBuffer getSamples(long time, int warmUpMillis) {
        if (!mAssistLightSensorRegistered || mAssistLightRingBuffer.size() == 0
                || time < mAssistLightSensorEnableTime + warmUpMillis) {
            return null;
        }
        final long lastAssistTime = mAssistLightRingBuffer.getTime(mAssistLightRingBuffer.size() - 1);
        // An on-change sensor reports an initial reading on registration and then sends updates
        // only when it changes. Its last reading remains current until it is unregistered.
        if (mAssistLightSensor.getReportingMode() != Sensor.REPORTING_MODE_ON_CHANGE
                && time - lastAssistTime > mAmbientLightHorizonLong) {
            mAssistLightRingBuffer.clear();
            return null;
        }
        mAssistLightRingBuffer.prune(time - mAmbientLightHistoryDuration);
        return mAssistLightRingBuffer;
    }

    void setEnabled(boolean enable) {
        if (mAssistLightSensor == null || mAssistLightSensorEnabled == enable) {
            return;
        }
        mAssistLightSensorEnabled = enable;
        if (enable) {
            if (mAssistCameraManager != null) {
                mAssistCameraManager.registerTorchCallback(mAssistTorchCallback, mHandler);
            }
            registerAssistLightSensor();
        } else {
            unregisterAssistLightSensor();
            if (mAssistCameraManager != null) {
                mAssistCameraManager.unregisterTorchCallback(mAssistTorchCallback);
            }
            if (!mActiveTorchCameraIds.isEmpty()) {
                deferAssistLightSensorAfterTorch();
            }
            mActiveTorchCameraIds.clear();
        }
    }

    private void registerAssistLightSensor() {
        if (!mAssistLightSensorEnabled || !mActiveTorchCameraIds.isEmpty()
                || mAssistLightSensorRegistered) {
            return;
        }
        if (mClock.uptimeMillis() < mAssistLightSensorResumeUptime) {
            mHandler.postAtTime(mRegisterAssistLightSensor, mAssistLightSensorResumeUptime);
            return;
        }
        mAssistLightSensorEnableTime = mClock.getSensorEventScaleTime();
        mAssistLightSensorRegistered = mSensorManager.registerListener(
                mAssistLightSensorListener, mAssistLightSensor,
                mNormalLightSensorRate * 1000, mHandler);
    }

    private void unregisterAssistLightSensor() {
        mHandler.removeCallbacks(mRegisterAssistLightSensor);
        if (mAssistLightSensorRegistered) {
            mAssistLightSensorRegistered = false;
            mSensorManager.unregisterListener(mAssistLightSensorListener);
        }
        mAssistLightRingBuffer.clear();
    }

    private final Runnable mRegisterAssistLightSensor = this::registerAssistLightSensor;

    private void deferAssistLightSensorAfterTorch() {
        mAssistLightSensorResumeUptime = mClock.uptimeMillis()
                + ASSIST_LIGHT_SENSOR_TORCH_COOLDOWN_MILLIS;
        mAssistLightSensorValidAfterTime = mClock.getSensorEventScaleTime()
                + ASSIST_LIGHT_SENSOR_TORCH_COOLDOWN_MILLIS;
    }

    private final SensorEventListener mAssistLightSensorListener = new SensorEventListener() {
        @Override
        public void onSensorChanged(SensorEvent event) {
            if (!mAssistLightSensorRegistered) {
                return;
            }
            final long eventTime = TimeUnit.NANOSECONDS.toMillis(event.timestamp);
            // SensorService can seed a new listener with the current on-change reading
            // from an already active sensor. Discard readings from before a torch cooldown.
            final long earliestEventTime =
                    mAssistLightSensor.getReportingMode() == Sensor.REPORTING_MODE_ON_CHANGE
                    ? mAssistLightSensorValidAfterTime : mAssistLightSensorEnableTime;
            if (eventTime < earliestEventTime || eventTime > mClock.getSensorEventScaleTime()) {
                return;
            }
            final long time = Math.max(eventTime, mAssistLightSensorEnableTime);
            final int samples = mAssistLightRingBuffer.size();
            if (samples > 0 && time < mAssistLightRingBuffer.getTime(samples - 1)) {
                return;
            }
            final float lux = event.values[0];
            if (Float.isFinite(lux) && lux >= 0) {
                mAssistLightRingBuffer.prune(time - mAmbientLightHistoryDuration);
                mAssistLightRingBuffer.push(time, lux);
            } else {
                mAssistLightRingBuffer.clear();
            }
            mOnSamplesChanged.run();
        }

        @Override
        public void onAccuracyChanged(Sensor sensor, int accuracy) {
            // Light sensor values are checked in onSensorChanged.
        }
    };

    private final CameraManager.TorchCallback mAssistTorchCallback =
            new CameraManager.TorchCallback() {
                @Override
                public void onTorchModeChanged(String cameraId, boolean enabled) {
                    if (!mAssistLightSensorEnabled) {
                        return;
                    }
                    if (enabled) {
                        if (mActiveTorchCameraIds.add(cameraId)
                                && mActiveTorchCameraIds.size() == 1) {
                            unregisterAssistLightSensor();
                            mOnSamplesChanged.run();
                        }
                    } else if (mActiveTorchCameraIds.remove(cameraId)
                            && mActiveTorchCameraIds.isEmpty()) {
                        deferAssistLightSensorAfterTorch();
                        registerAssistLightSensor();
                    }
                }

                @Override
                public void onTorchModeUnavailable(String cameraId) {
                    onTorchModeChanged(cameraId, false);
                }
            };

}
