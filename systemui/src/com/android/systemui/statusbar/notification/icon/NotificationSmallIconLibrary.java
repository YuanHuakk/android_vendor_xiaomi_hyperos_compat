/*
 * Copyright (C) 2026 The Android Open Source Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.statusbar.notification.icon;

import android.content.Context;
import android.content.res.Resources;
import android.content.res.XmlResourceParser;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.VectorDrawable;
import android.util.ArrayMap;
import android.util.Log;

import androidx.annotation.Nullable;

import org.athens.hfcl.systemui.icons.R;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserException;

import java.io.IOException;
import java.util.Collections;
import java.util.Map;

/** The offline package-to-monochrome-icon index bundled with SystemUI. */
public final class NotificationSmallIconLibrary {
    public static final int FALLBACK_DRAWABLE =
            R.drawable.ic_notification_small_fallback;

    private static final String TAG = "NotificationSmallIcons";
    private static final String ANDROID_NS = "http://schemas.android.com/apk/res/android";
    private static final Object sLock = new Object();
    private static volatile Map<String, Integer> sIconResources;

    private NotificationSmallIconLibrary() {}

    @Nullable
    public static Drawable getDrawable(Context context, String packageName) {
        Map<String, Integer> icons = sIconResources;
        if (icons == null) {
            synchronized (sLock) {
                if (sIconResources == null) {
                    sIconResources = readIndex(context.getResources());
                }
                icons = sIconResources;
            }
        }

        Integer resource = icons.get(packageName);
        return resource != null ? context.getDrawable(resource) : null;
    }

    public static boolean hasNotificationIconContour(Drawable drawable) {
        // Stateful, animated and level-dependent icons can change when bound to the view.
        if (drawable.isStateful() || !(drawable instanceof BitmapDrawable
                || drawable instanceof ColorDrawable || drawable instanceof VectorDrawable)) {
            return true;
        }
        final int sampleSize = 16;
        final Rect originalBounds = new Rect(drawable.getBounds());
        final Bitmap sample = Bitmap.createBitmap(sampleSize, sampleSize, Bitmap.Config.ARGB_8888);
        try {
            drawable.setBounds(0, 0, sampleSize, sampleSize);
            drawable.draw(new Canvas(sample));
            final int[] pixels = new int[sampleSize * sampleSize];
            sample.getPixels(pixels, 0, sampleSize, 0, 0, sampleSize, sampleSize);
            boolean hasVisiblePixel = false;
            boolean hasTransparentPixel = false;
            for (int pixel : pixels) {
                final int alpha = Color.alpha(pixel);
                hasVisiblePixel |= alpha > 16;
                hasTransparentPixel |= alpha <= 16;
                if (hasVisiblePixel && hasTransparentPixel) {
                    return true;
                }
            }
            return false;
        } catch (RuntimeException ignored) {
            // A hardware-only drawable cannot be sampled on a software Canvas.
            return true;
        } finally {
            drawable.setBounds(originalBounds);
            sample.recycle();
        }
    }

    private static Map<String, Integer> readIndex(Resources resources) {
        ArrayMap<String, Integer> result = new ArrayMap<>();
        try (XmlResourceParser parser = resources.getXml(R.xml.notification_small_icon_library)) {
            for (int event = parser.next(); event != XmlPullParser.END_DOCUMENT;
                    event = parser.next()) {
                if (event != XmlPullParser.START_TAG || !"icon".equals(parser.getName())) continue;

                String packageName = parser.getAttributeValue(null, "package");
                int resource = parser.getAttributeResourceValue(ANDROID_NS, "icon", 0);
                if (packageName != null && resource != 0) {
                    result.put(packageName, resource);
                }
            }
        } catch (IOException | XmlPullParserException | Resources.NotFoundException e) {
            Log.w(TAG, "Unable to read the bundled notification icon index", e);
        }
        return Collections.unmodifiableMap(result);
    }
}
