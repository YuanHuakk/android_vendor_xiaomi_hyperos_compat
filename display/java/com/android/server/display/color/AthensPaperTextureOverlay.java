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

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.GraphicBuffer;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Shader;
import android.hardware.DataSpace;
import android.hardware.HardwareBuffer;
import android.hardware.display.DisplayManager;
import android.util.MathUtils;
import android.util.Slog;
import android.view.Display;
import android.view.DisplayInfo;
import android.view.Surface;
import android.view.SurfaceControl;

import java.util.SplittableRandom;

/** Composites the Athens paper grain on the built-in display. Called on the display handler. */
final class AthensPaperTextureOverlay {
    private static final String TAG = "AthensPaperTexture";
    private static final int MAX_LEVEL = 35;
    private static final int OVERLAY_LAYER = 1_000_000;
    private static final int GRAIN_TILE_SIZE = 256;
    private static final int BUFFER_USAGE = GraphicBuffer.USAGE_SW_READ_OFTEN
            | GraphicBuffer.USAGE_SW_WRITE_OFTEN | GraphicBuffer.USAGE_HW_TEXTURE
            | GraphicBuffer.USAGE_HW_COMPOSER;

    private final DisplayManager mDisplayManager;
    private final DisplayInfo mDisplayInfo = new DisplayInfo();

    private SurfaceControl mLayer;
    private int mLevel;
    private int mWidth;
    private int mHeight;
    private int mRotation;
    private int mLayerStack;

    AthensPaperTextureOverlay(Context context) {
        mDisplayManager = context.getSystemService(DisplayManager.class);
    }

    boolean apply(int level) {
        level = MathUtils.constrain(level, 0, MAX_LEVEL);
        if (level == 0) {
            return removeLayer();
        }

        final Display display = mDisplayManager.getDisplay(Display.DEFAULT_DISPLAY);
        if (display == null || !display.getDisplayInfo(mDisplayInfo)
                || mDisplayInfo.type != Display.TYPE_INTERNAL
                || !Display.isOnState(mDisplayInfo.state)) {
            return removeLayer();
        }

        final int width = mDisplayInfo.getNaturalWidth();
        final int height = mDisplayInfo.getNaturalHeight();
        if (width <= 0 || height <= 0) {
            return false;
        }

        final boolean newLayer = mLayer == null || !mLayer.isValid();
        final boolean newBuffer = newLayer || level != mLevel || width != mWidth
                || height != mHeight;
        if (!newBuffer && mRotation == mDisplayInfo.rotation
                && mLayerStack == mDisplayInfo.layerStack) {
            return true;
        }

        SurfaceControl layer = mLayer;
        try (HardwareBuffer buffer = newBuffer ? renderGrain(width, height, level) : null;
                SurfaceControl.Transaction transaction = new SurfaceControl.Transaction()) {
            if (newBuffer && buffer == null) {
                Slog.w(TAG, "Could not allocate or draw the paper texture buffer");
                return false;
            }
            if (newLayer) {
                layer = new SurfaceControl.Builder()
                        .setName(TAG)
                        .setCallsite("AthensPaperTextureOverlay.apply")
                        .setBLASTLayer()
                        .setFormat(PixelFormat.RGBA_8888)
                        .setHidden(true)
                        .build();
                transaction.setLayer(layer, OVERLAY_LAYER)
                        .setTrustedOverlay(layer, true)
                        .setSkipScreenshot(layer, true)
                        .setDataSpace(layer, DataSpace.DATASPACE_SRGB);
            }
            if (newBuffer) {
                transaction.setBuffer(layer, buffer)
                        .setWindowCrop(layer, width, height)
                        .setAlpha(layer, level / 255f);
            }
            transaction.setLayerStack(layer, mDisplayInfo.layerStack);
            positionLayer(transaction, layer, mDisplayInfo);
            transaction.show(layer).apply();
        } catch (RuntimeException e) {
            if (newLayer && layer != null) {
                layer.release();
            }
            Slog.w(TAG, "Could not apply paper texture", e);
            return false;
        }

        mLayer = layer;
        mLevel = level;
        mWidth = width;
        mHeight = height;
        mRotation = mDisplayInfo.rotation;
        mLayerStack = mDisplayInfo.layerStack;
        return true;
    }

    private boolean removeLayer() {
        if (mLayer != null && mLayer.isValid()) {
            try (SurfaceControl.Transaction transaction = new SurfaceControl.Transaction()) {
                transaction.hide(mLayer).reparent(mLayer, null).apply();
            } catch (RuntimeException e) {
                Slog.w(TAG, "Could not remove paper texture", e);
                return false;
            }
            mLayer.release();
        }
        mLayer = null;
        return true;
    }

    private static void positionLayer(SurfaceControl.Transaction transaction, SurfaceControl layer,
            DisplayInfo info) {
        // The buffer uses the display's natural dimensions, matching ColorFade's layout.
        switch (info.rotation) {
            case Surface.ROTATION_90 -> transaction.setPosition(layer, 0, info.logicalHeight)
                    .setMatrix(layer, 0, -1, 1, 0);
            case Surface.ROTATION_180 -> transaction.setPosition(layer, info.logicalWidth,
                    info.logicalHeight).setMatrix(layer, -1, 0, 0, -1);
            case Surface.ROTATION_270 -> transaction.setPosition(layer, info.logicalWidth, 0)
                    .setMatrix(layer, 0, 1, -1, 0);
            default -> transaction.setPosition(layer, 0, 0).setMatrix(layer, 1, 0, 0, 1);
        }
    }

    private static HardwareBuffer renderGrain(int width, int height, int level) {
        final GraphicBuffer buffer = GraphicBuffer.create(width, height, PixelFormat.RGBA_8888,
                BUFFER_USAGE);
        if (buffer == null) {
            return null;
        }
        try {
            final Canvas canvas = buffer.lockCanvas();
            if (canvas == null) {
                return null;
            }
            try {
                drawGrain(canvas, level);
            } finally {
                buffer.unlockCanvasAndPost(canvas);
            }
            return HardwareBuffer.createFromGraphicBuffer(buffer);
        } finally {
            buffer.destroy();
        }
    }

    private static void drawGrain(Canvas canvas, int level) {
        // Tile a stable sample so strength changes never require a display-sized bitmap in Java.
        final int[] pixels = new int[GRAIN_TILE_SIZE * GRAIN_TILE_SIZE];
        final SplittableRandom random = new SplittableRandom(406);
        for (int i = 0; i < pixels.length; i++) {
            final int sample = random.nextInt(level);
            pixels[i] = Color.rgb(sample, sample, Math.round(1.1f * sample));
        }
        final Bitmap tile = Bitmap.createBitmap(pixels, GRAIN_TILE_SIZE, GRAIN_TILE_SIZE,
                Bitmap.Config.ARGB_8888);
        try {
            final Paint paint = new Paint();
            paint.setShader(new BitmapShader(tile, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT));
            canvas.drawPaint(paint);
        } finally {
            tile.recycle();
        }
    }
}
