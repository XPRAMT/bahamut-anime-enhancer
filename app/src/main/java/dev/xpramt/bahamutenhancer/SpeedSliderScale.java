package dev.xpramt.bahamutenhancer;

import java.util.Locale;

/**
 * Pure scale rules for the 20-stop enhanced speed slider (0.1x through 10x, 10x at top),
 * formatted in Animad's lowercase-x style with trailing zeros stripped.
 */
final class SpeedSliderScale {
    static final float ONE_THIRD = 1.0f / 3.0f;
    static final int DEFAULT_INDEX = 5;
    static final float[] STOPS = {
            0.1f, 0.25f, ONE_THIRD, 0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f,
            2.5f, 3.0f, 3.5f, 4.0f, 5.0f, 6.0f, 7.0f, 8.0f, 9.0f, 10.0f
    };

    private SpeedSliderScale() { }

    /** Returns a copy of {@link #STOPS} ordered top-down (10x first, 0.1x last) for list UIs. */
    static float[] topDownStops() {
        float[] descending = new float[STOPS.length];
        for (int i = 0; i < STOPS.length; i++) {
            descending[i] = STOPS[STOPS.length - 1 - i];
        }
        return descending;
    }

    /** Returns the stop index closest to {@code speed}, defaulting to 1.0x for invalid values. */
    static int nearestIndex(float speed) {
        if (Float.isNaN(speed) || Float.isInfinite(speed) || speed <= 0.0f) {
            return DEFAULT_INDEX;
        }
        int best = DEFAULT_INDEX;
        float bestDiff = Float.MAX_VALUE;
        for (int i = 0; i < STOPS.length; i++) {
            float diff = Math.abs(STOPS[i] - speed);
            if (diff < bestDiff) {
                bestDiff = diff;
                best = i;
            }
        }
        return best;
    }

    /** Maps stop {@code index} to a vertical coordinate between {@code top} (10x) and {@code bottom} (0.1x). */
    static float positionOf(int index, float top, float bottom) {
        int last = STOPS.length - 1;
        int clamped = Math.max(0, Math.min(last, index));
        return bottom - (bottom - top) * clamped / (float) last;
    }

    /** Maps a vertical touch coordinate {@code y} to the nearest stop index within {@code [0, last]}. */
    static int indexAt(float y, float top, float bottom) {
        if (bottom <= top) {
            return 0;
        }
        int last = STOPS.length - 1;
        float fraction = (bottom - y) / (bottom - top);
        int index = Math.round(fraction * last);
        return Math.max(0, Math.min(last, index));
    }

    /** Formats a playback speed using Animad's lowercase-x style without trailing zeros. */
    static String label(float speed) {
        if (Math.abs(speed - ONE_THIRD) < 0.001f) {
            return "0.33x";
        }
        int hundredths = Math.round(speed * 100.0f);
        if (hundredths % 100 == 0) {
            return (hundredths / 100) + "x";
        }
        if (hundredths % 10 == 0) {
            return String.format(Locale.ROOT, "%.1fx", hundredths / 100.0f);
        }
        return String.format(Locale.ROOT, "%.2fx", hundredths / 100.0f);
    }
}
