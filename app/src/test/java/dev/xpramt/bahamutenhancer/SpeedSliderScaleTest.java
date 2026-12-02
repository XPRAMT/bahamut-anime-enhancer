package dev.xpramt.bahamutenhancer;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class SpeedSliderScaleTest {
    @Test
    public void stopsCountOrderAndTopDownCopyMatchSpecification() {
        assertEquals(20, SpeedSliderScale.STOPS.length);
        assertEquals(1.0f, SpeedSliderScale.STOPS[SpeedSliderScale.DEFAULT_INDEX], 0.0001f);
        assertEquals(SpeedSliderScale.ONE_THIRD, SpeedSliderScale.STOPS[2], 0.00001f);
        for (int i = 1; i < SpeedSliderScale.STOPS.length; i++) {
            assertTrue("Stops must be strictly increasing at index " + i,
                    SpeedSliderScale.STOPS[i] > SpeedSliderScale.STOPS[i - 1]);
        }

        float[] descending = SpeedSliderScale.topDownStops();
        assertEquals(20, descending.length);
        assertEquals(10.0f, descending[0], 0.0001f);
        assertEquals(0.1f, descending[descending.length - 1], 0.0001f);
        for (int i = 0; i < descending.length; i++) {
            assertEquals(SpeedSliderScale.STOPS[descending.length - 1 - i], descending[i], 0.00001f);
        }
    }

    @Test
    public void labelsUseAnimadLowercaseXWithoutTrailingZeros() {
        String[] expected = {
                "0.1x", "0.25x", "0.33x", "0.5x", "0.75x",
                "1x", "1.25x", "1.5x", "1.75x", "2x",
                "2.5x", "3x", "3.5x", "4x", "5x",
                "6x", "7x", "8x", "9x", "10x"
        };
        String[] actual = new String[SpeedSliderScale.STOPS.length];
        for (int i = 0; i < SpeedSliderScale.STOPS.length; i++) {
            actual[i] = SpeedSliderScale.label(SpeedSliderScale.STOPS[i]);
        }
        assertArrayEquals(expected, actual);
    }

    @Test
    public void nearestIndexResolvesFloatApproximationsAndInvalidInputs() {
        assertEquals(2, SpeedSliderScale.nearestIndex(1.0f / 3.0f));
        assertEquals(2, SpeedSliderScale.nearestIndex(0.33f));
        assertEquals(SpeedSliderScale.DEFAULT_INDEX, SpeedSliderScale.nearestIndex(1.0f));
        assertEquals(0, SpeedSliderScale.nearestIndex(0.05f));
        assertEquals(19, SpeedSliderScale.nearestIndex(15.0f));

        assertEquals(SpeedSliderScale.DEFAULT_INDEX, SpeedSliderScale.nearestIndex(Float.NaN));
        assertEquals(SpeedSliderScale.DEFAULT_INDEX, SpeedSliderScale.nearestIndex(Float.POSITIVE_INFINITY));
        assertEquals(SpeedSliderScale.DEFAULT_INDEX, SpeedSliderScale.nearestIndex(0.0f));
        assertEquals(SpeedSliderScale.DEFAULT_INDEX, SpeedSliderScale.nearestIndex(-1.5f));
    }

    @Test
    public void positionAndTouchMappingRoundTripAndClampCleanly() {
        float top = 100.0f;
        float bottom = 900.0f;
        assertEquals(bottom, SpeedSliderScale.positionOf(0, top, bottom), 0.001f);
        assertEquals(top, SpeedSliderScale.positionOf(19, top, bottom), 0.001f);

        for (int i = 0; i < SpeedSliderScale.STOPS.length; i++) {
            float y = SpeedSliderScale.positionOf(i, top, bottom);
            assertEquals(i, SpeedSliderScale.indexAt(y, top, bottom));
        }

        assertEquals(19, SpeedSliderScale.indexAt(top - 120.0f, top, bottom));
        assertEquals(0, SpeedSliderScale.indexAt(bottom + 120.0f, top, bottom));
        assertEquals(0, SpeedSliderScale.indexAt(500.0f, 500.0f, 500.0f));
        assertEquals(0, SpeedSliderScale.indexAt(500.0f, 600.0f, 400.0f));
    }
}
