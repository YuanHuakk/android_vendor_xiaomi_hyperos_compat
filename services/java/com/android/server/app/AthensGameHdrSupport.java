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

import static android.app.WindowConfiguration.WINDOWING_MODE_FULLSCREEN;
import static android.view.Display.DEFAULT_DISPLAY;

import android.annotation.Nullable;
import android.app.ActivityManager;
import android.app.ActivityTaskManager;
import android.app.KeyguardManager;
import android.hardware.display.DisplayManagerInternal;
import android.hardware.display.DisplayManagerInternal.BrightnessToNitsMapping;
import android.os.IBinder;
import android.os.Parcel;
import android.os.PowerManager;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.util.ArrayMap;
import android.util.Slog;
import android.util.Xml;
import android.view.Display;

import com.android.server.LocalServices;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserException;

import java.io.FileInputStream;
import java.io.IOException;
import java.util.Map;
import java.util.regex.Pattern;

/** Common foreground checks, stock game profiles and FrameMaster calls for Game HDR. */
final class AthensGameHdrSupport {
    private static final String TAG = "AthensGameHdr";
    private static final String PROFILE_PATH = "/odm/etc/display/ui_service_cloud_config.xml";
    private static final String FRAME_MASTER_DESCRIPTOR =
            "vendor.xiaomi.hardware.framemaster.IFrameMaster";
    private static final String FRAME_MASTER_SERVICE = FRAME_MASTER_DESCRIPTOR + "/default";
    // IFrameMaster v1 setParameter is the first transaction in the stock 406 interface.
    private static final int SET_PARAMETER_TRANSACTION = IBinder.FIRST_CALL_TRANSACTION;
    private static final int GAME_HDR_CASE_ID = 0;
    private static final int NOTIFY_NITS_BRIGHTNESS_ARRAY_TRANSACTION =
            IBinder.FIRST_CALL_TRANSACTION + 5;
    private static final Pattern PACKAGE_NAME =
            Pattern.compile("[a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z][a-zA-Z0-9_]*)+");
    private static final Pattern PROFILE =
            Pattern.compile("LightPlus:1,LightPlusMode:0x[0-9a-fA-F]+"
                    + "(?:,SDR2HDR:1,SDR2HDRMode:0x[0-9a-fA-F]+)?");

    private AthensGameHdrSupport() {}

    record GameHdrRequest(int userId, String packageName, String profile, int refreshRate) {
        String disableProfile() {
            return profile.contains(",SDR2HDR:1,") ? "LightPlus:0,SDR2HDR:0" : "LightPlus:0";
        }
    }

    @Nullable
    static ActivityTaskManager.RootTaskInfo getEligibleTask(Display display, PowerManager power,
            KeyguardManager keyguard) {
        try {
            if (display == null || display.getState() != Display.STATE_ON
                    || !power.isInteractive()
                    || keyguard.isKeyguardLocked() || power.isPowerSaveMode()
                    || power.getCurrentThermalStatus()
                            >= PowerManager.THERMAL_STATUS_MODERATE) {
                return null;
            }
            ActivityTaskManager.RootTaskInfo task =
                    ActivityTaskManager.getService().getFocusedRootTaskInfo();
            if (task == null || task.displayId != DEFAULT_DISPLAY || task.topActivity == null
                    || !task.isVisible || task.userId != ActivityManager.getCurrentUser()
                    || task.configuration.windowConfiguration.getWindowingMode()
                            != WINDOWING_MODE_FULLSCREEN) {
                return null;
            }
            return task;
        } catch (RemoteException | RuntimeException e) {
            Slog.w(TAG, "Cannot read the foreground game", e);
            return null;
        }
    }

    static boolean setParameter(boolean enabled, int refreshRate, String profile,
            boolean requireVersionOnReset, int brightnessMappingFlags) {
        try {
            IBinder service = ServiceManager.checkService(FRAME_MASTER_SERVICE);
            if (service == null
                    || ((enabled || requireVersionOnReset) && !isFrameMasterVersionOne(service))
                    || (enabled && !sendBrightnessMapping(service, brightnessMappingFlags))) {
                return false;
            }
            Parcel data = Parcel.obtain(service);
            try {
                data.writeInterfaceToken(FRAME_MASTER_DESCRIPTOR);
                data.writeInt(GAME_HDR_CASE_ID);
                data.writeInt(enabled ? 1 : 0);
                data.writeInt(refreshRate);
                data.writeString("\"" + profile + "\"");
                data.writeString("null");
                boolean sent = service.transact(SET_PARAMETER_TRANSACTION, data, null,
                        IBinder.FLAG_ONEWAY);
                Slog.i(TAG, "Game HDR request enabled=" + enabled + " sent=" + sent);
                return sent;
            } finally {
                data.recycle();
            }
        } catch (RemoteException | RuntimeException e) {
            Slog.w(TAG, "Cannot send the Game HDR request", e);
            return false;
        }
    }

    private static boolean sendBrightnessMapping(IBinder service, int flags)
            throws RemoteException {
        final DisplayManagerInternal displayManager =
                LocalServices.getService(DisplayManagerInternal.class);
        final BrightnessToNitsMapping mapping = displayManager == null ? null
                : displayManager.getBrightnessToNitsMapping(DEFAULT_DISPLAY);
        if (mapping == null) {
            return false;
        }
        final float[] nits = mapping.nits();
        final float[] brightness = mapping.brightness();
        if (nits == null || brightness == null || nits.length < 2
                || nits.length != brightness.length) {
            return false;
        }
        for (int i = 0; i < nits.length; i++) {
            if (!Float.isFinite(nits[i]) || nits[i] < 0f
                    || !Float.isFinite(brightness[i]) || brightness[i] < 0f || brightness[i] > 1f
                    || (i > 0 && (nits[i] < nits[i - 1] || brightness[i] <= brightness[i - 1]))) {
                return false;
            }
        }
        final Parcel data = Parcel.obtain(service);
        try {
            // FrameMaster takes nits first, then normalized brightness.
            data.writeInterfaceToken(FRAME_MASTER_DESCRIPTOR);
            data.writeFloatArray(nits);
            data.writeFloatArray(brightness);
            return service.transact(NOTIFY_NITS_BRIGHTNESS_ARRAY_TRANSACTION, data, null, flags);
        } finally {
            data.recycle();
        }
    }

    private static boolean isFrameMasterVersionOne(IBinder service) throws RemoteException {
        Parcel data = Parcel.obtain(service);
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(FRAME_MASTER_DESCRIPTOR);
            if (!service.transact(IBinder.LAST_CALL_TRANSACTION, data, reply, 0)) {
                return false;
            }
            reply.readException();
            return reply.readInt() == 1;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    static Map<String, String> readStockProfiles()
            throws IOException, XmlPullParserException, JSONException {
        try (FileInputStream stream = new FileInputStream(PROFILE_PATH)) {
            XmlPullParser parser = Xml.newPullParser();
            parser.setInput(stream, "UTF-8");
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                if (parser.getEventType() == XmlPullParser.START_TAG
                        && "cloud-data-item".equals(parser.getName())
                        && "gamehdr".equals(parser.getAttributeValue(null, "moduleName"))) {
                    return readGameHdrList(parser.getAttributeValue(null, "moduleString"));
                }
            }
        }
        return Map.of();
    }

    private static Map<String, String> readGameHdrList(String value) throws JSONException {
        JSONArray entries = new JSONObject(value).getJSONArray("mWhitePackageList");
        Map<String, String> profiles = new ArrayMap<>();
        if (entries.length() == 0 || !"switch on".equals(entries.getString(0))) {
            return profiles;
        }

        for (int i = 1; i < entries.length(); i++) {
            String[] entry = entries.getString(i).trim().split("#", -1);
            if ((entry.length == 3 || entry.length == 4)
                    && PACKAGE_NAME.matcher(entry[0]).matches() && PROFILE.matcher(entry[1]).matches()) {
                profiles.putIfAbsent(entry[0], entry[1]);
            }
        }
        return profiles;
    }
}
