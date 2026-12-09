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

package com.android.server.wm;

/** Calculates the restored position of an existing Athens freeform task. */
final class AthensFreeformUnpinGeometry {
    static final class Bounds {
        final int left;
        final int top;
        final int right;
        final int bottom;

        private Bounds(int left, int top, int right, int bottom) {
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
        }
    }

    private AthensFreeformUnpinGeometry() {}

    /**
     * Computes logical task bounds using the effective restore scale and the full bubble geometry
     * in display-local pixels. The stable bounds include any policy insets for the destination.
     * Set alignToEdge for a tap. The result is null for invalid geometry.
     */
    static Bounds calculate(int logicalWidth, int logicalHeight, float restoreScale,
            int bubbleCenterX, int bubbleCenterY, int bubbleWidth, int bubbleHeight,
            int displayWidth, int stableLeft, int stableTop, int stableRight, int stableBottom,
            boolean mini, boolean alignToEdge) {
        if (logicalWidth <= 0 || logicalHeight <= 0 || displayWidth <= 0
                || bubbleWidth <= 0 || bubbleHeight <= 0
                || stableLeft >= stableRight || stableTop >= stableBottom
                || restoreScale <= 0 || !Float.isFinite(restoreScale)) {
            return null;
        }
        float scaledWidth = logicalWidth * restoreScale;
        float scaledHeight = logicalHeight * restoreScale;
        if (!Float.isFinite(scaledWidth) || !Float.isFinite(scaledHeight)) {
            return null;
        }

        // Android Rect.centerX/centerY use the midpoint rounded toward negative infinity.
        long bubbleLeft = (long) bubbleCenterX - bubbleWidth / 2;
        long bubbleTop = (long) bubbleCenterY - bubbleHeight / 2;
        float rightAlignedLeft = stableRight - scaledWidth;
        int candidateLeft;
        if (alignToEdge || mini) {
            boolean fromLeft = bubbleCenterX < displayWidth / 2;
            candidateLeft = fromLeft ? (int) Math.min(rightAlignedLeft, stableLeft)
                    : (int) Math.max(stableLeft, Math.ceil(rightAlignedLeft));
        } else {
            candidateLeft = (int) Math.max(stableLeft, Math.min(bubbleLeft, rightAlignedLeft));
        }
        int candidateTop = (int) Math.max(stableTop,
                Math.min(bubbleTop, stableBottom - scaledHeight));

        // The final offset uses the rounded visible extent, while WCT receives the logical extent.
        int left = clampOrigin(candidateLeft, stableLeft, stableRight, scaledWidth);
        int top = clampOrigin(candidateTop, stableTop, stableBottom, scaledHeight);
        long right = (long) left + logicalWidth;
        long bottom = (long) top + logicalHeight;
        if (right > Integer.MAX_VALUE || bottom > Integer.MAX_VALUE) {
            return null;
        }
        return new Bounds(left, top, (int) right, (int) bottom);
    }

    private static int clampOrigin(int candidate, int near, int far, float scaledExtent) {
        int visibleExtent = (int) (scaledExtent + 0.5f);
        return (int) Math.max(near, Math.min(candidate, (long) far - visibleExtent));
    }
}
