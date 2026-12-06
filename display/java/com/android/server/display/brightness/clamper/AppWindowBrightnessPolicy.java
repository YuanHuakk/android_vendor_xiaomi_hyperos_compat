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

package com.android.server.display.brightness.clamper;

import static com.android.server.display.AutomaticBrightnessController.AUTO_BRIGHTNESS_MODE_DEFAULT;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.content.Context;
import android.hardware.SensorManager;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.ArrayMap;
import android.util.ArraySet;
import android.util.MathUtils;
import android.util.Spline;
import android.view.Display;
import android.view.SurfaceControlHdrLayerInfoListener;

import com.android.internal.os.BackgroundThread;
import com.android.server.display.DisplayDeviceConfig;

import java.io.PrintWriter;

/**
 * Maps application window overrides into the SDR range and limits fixed boosts using ambient
 * light and the normal screen setting. Called on the display power handler.
 */
public final class AppWindowBrightnessPolicy {
    private static final float QR_HEADROOM_NITS = 50f;
    private static final int DYNAMIC_REQUEST_VALUE_COUNT = 3;

    private final Handler mHandler;
    private final CameraManager mCameraManager;
    private final Runnable mRequestUpdate;
    private final float mFrontCameraFillNits;
    private final LightSensorController mLightSensorController;
    private final ArraySet<String> mOpenCameras = new ArraySet<>();
    private final ArrayMap<String, String> mOpenFrontCameras = new ArrayMap<>();
    private final ArraySet<Float> mWindowRequestValues = new ArraySet<>();

    @Nullable private IBinder mDisplayToken;
    @Nullable private IBinder mAppWindow;
    @Nullable private DisplayDeviceConfig mDisplayConfig;
    @Nullable private Spline mAmbientNitsSpline;
    private float mAmbientLux = LightSensorController.INVALID_LUX;
    private boolean mHasHdrLayers;
    private boolean mStarted;

    private final CameraManager.AvailabilityCallback mCameraCallback =
            new CameraManager.AvailabilityCallback() {
                @Override
                public void onCameraOpened(@NonNull String cameraId, @NonNull String packageId) {
                    // This callback is delivered on BackgroundThread. Query camera metadata there.
                    boolean front = mFrontCameraFillNits > 0 && isFrontCamera(cameraId);
                    mHandler.post(() -> {
                        if (!mStarted) {
                            return;
                        }
                        mOpenCameras.add(cameraId);
                        if (front) {
                            mOpenFrontCameras.put(cameraId, packageId);
                        } else {
                            mOpenFrontCameras.remove(cameraId);
                        }
                        requestUpdateForActiveWindow();
                    });
                }

                @Override
                public void onCameraClosed(@NonNull String cameraId) {
                    mHandler.post(() -> {
                        if (mOpenCameras.remove(cameraId)) {
                            mOpenFrontCameras.remove(cameraId);
                            requestUpdateForActiveWindow();
                        }
                    });
                }
            };

    private final SurfaceControlHdrLayerInfoListener mHdrListener =
            new SurfaceControlHdrLayerInfoListener() {
                @Override
                public void onHdrInfoChanged(IBinder displayToken, int numberOfHdrLayers,
                        int maxW, int maxH, int flags, float maxDesiredHdrSdrRatio) {
                    mHandler.post(() -> {
                        boolean hasHdrLayers = numberOfHdrLayers > 0;
                        if (displayToken == mDisplayToken && mHasHdrLayers != hasHdrLayers) {
                            mHasHdrLayers = hasHdrLayers;
                            requestUpdateForActiveWindow();
                        }
                    });
                }
            };

    public AppWindowBrightnessPolicy(Context context, Handler handler, SensorManager sensorManager,
            Runnable requestUpdate, float frontCameraFillNits) {
        mHandler = handler;
        mCameraManager = context.getSystemService(CameraManager.class);
        mRequestUpdate = requestUpdate;
        mFrontCameraFillNits = frontCameraFillNits;
        mLightSensorController = new LightSensorController(sensorManager, context.getResources(),
                this::onAmbientLuxChanged, handler);
    }

    public void start() {
        mStarted = true;
        if (mCameraManager != null) {
            mCameraManager.registerAvailabilityCallback(mCameraCallback,
                    BackgroundThread.getHandler());
        }
    }

    public void stop() {
        mStarted = false;
        mAppWindow = null;
        mWindowRequestValues.clear();
        mLightSensorController.stop();
        if (mDisplayToken != null) {
            mHdrListener.unregister(mDisplayToken);
            mDisplayToken = null;
        }
        if (mCameraManager != null) {
            mCameraManager.unregisterAvailabilityCallback(mCameraCallback);
        }
        mOpenCameras.clear();
        mOpenFrontCameras.clear();
    }

    public void onDisplayChanged(@Nullable IBinder displayToken, DisplayDeviceConfig config) {
        if (mDisplayToken != displayToken) {
            if (mDisplayToken != null) {
                mHdrListener.unregister(mDisplayToken);
            }
            mDisplayToken = displayToken;
            mHasHdrLayers = false;
            if (mDisplayToken != null) {
                mHdrListener.register(mDisplayToken);
            }
        }
        mAppWindow = null;
        mWindowRequestValues.clear();
        mLightSensorController.stop();
        mDisplayConfig = config;
        mAmbientNitsSpline = null;
        if (displayToken == null) {
            return;
        }
        mLightSensorController.configure(config.getAmbientLightSensor(), Display.DEFAULT_DISPLAY);
        float[] lux = config.getAutoBrightnessBrighteningLevelsLux(AUTO_BRIGHTNESS_MODE_DEFAULT,
                Settings.System.SCREEN_BRIGHTNESS_AUTOMATIC_NORMAL);
        float[] nits = config.getAutoBrightnessBrighteningLevelsNits();
        if (lux != null && nits != null && lux.length > 1 && lux.length == nits.length) {
            mAmbientNitsSpline = Spline.createSpline(lux, nits);
        }
    }

    public float apply(@Nullable IBinder appWindow, @Nullable String appWindowPackage,
            float requestedBrightness, float min, float normalMax, float setting) {
        if (mDisplayToken == null || !Float.isFinite(requestedBrightness)) {
            appWindow = null;
        }
        if (appWindow != mAppWindow) {
            mAppWindow = appWindow;
            mWindowRequestValues.clear();
        }
        if (mAppWindow == null) {
            mLightSensorController.stop();
            return requestedBrightness;
        }

        float mappedBrightness = MathUtils.constrainedMap(min, normalMax,
                PowerManager.BRIGHTNESS_MIN, PowerManager.BRIGHTNESS_MAX, requestedBrightness);
        if (mWindowRequestValues.size() < DYNAMIC_REQUEST_VALUE_COUNT) {
            mWindowRequestValues.add(requestedBrightness);
        }
        // Most fixed window overrides are QR candidates. A changing window's own brightness
        // controls keep using the mapped SDR range.
        boolean fixedOverride = mWindowRequestValues.size() < DYNAMIC_REQUEST_VALUE_COUNT;
        boolean frontCameraFill = appWindowPackage != null
                && mOpenFrontCameras.containsValue(appWindowPackage);
        if (!fixedOverride || mHasHdrLayers || (!mOpenCameras.isEmpty() && !frontCameraFill)) {
            mLightSensorController.stop();
            return mappedBrightness;
        }

        mLightSensorController.restart();
        float settingNits = mDisplayConfig.getNitsFromBacklight(
                mDisplayConfig.getBacklightFromBrightness(setting));
        if (!Float.isFinite(settingNits) || settingNits < 0) {
            return mappedBrightness;
        }
        float ambientNits = mAmbientNitsSpline == null ? 0
                : mAmbientNitsSpline.interpolate(Math.max(0, mAmbientLux));
        float limitNits = Math.max(ambientNits, settingNits + QR_HEADROOM_NITS);
        if (frontCameraFill) {
            limitNits = Math.max(limitNits, mFrontCameraFillNits);
        }
        float limit = mDisplayConfig.getBrightnessFromBacklight(
                mDisplayConfig.getBacklightFromNits(limitNits));
        return Math.min(mappedBrightness, limit);
    }

    private boolean isFrontCamera(String cameraId) {
        try {
            Integer facing = mCameraManager.getCameraCharacteristics(cameraId)
                    .get(CameraCharacteristics.LENS_FACING);
            return facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT;
        } catch (CameraAccessException | IllegalArgumentException e) {
            return false;
        }
    }

    private void onAmbientLuxChanged(float lux) {
        if (Float.isFinite(lux) && lux != mAmbientLux) {
            mAmbientLux = lux;
            requestUpdateForActiveWindow();
        }
    }

    private void requestUpdateForActiveWindow() {
        if (mAppWindow != null) {
            mRequestUpdate.run();
        }
    }

    public void dump(PrintWriter pw) {
        pw.println("AppWindowBrightnessPolicy:");
        pw.println("  mAppWindowActive=" + (mAppWindow != null));
        pw.println("  mWindowRequestValues=" + mWindowRequestValues);
        pw.println("  mAmbientLux=" + mAmbientLux);
        pw.println("  mHasHdrLayers=" + mHasHdrLayers);
        pw.println("  mOpenCameraCount=" + mOpenCameras.size());
        pw.println("  mOpenFrontCameraCount=" + mOpenFrontCameras.size());
    }
}
