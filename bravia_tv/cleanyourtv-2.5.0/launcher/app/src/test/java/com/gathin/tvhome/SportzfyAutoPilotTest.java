package com.gathin.tvhome;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class SportzfyAutoPilotTest {

    @Test
    public void countdownParsingHandlesDigitsAndStatus() {
        assertEquals(11, SportzfyAutoPilot.parseCountdownSeconds("Closing in 11s"));
        assertEquals(2, SportzfyAutoPilot.parseCountdownSeconds("Closing in 2s"));
        assertEquals(1, SportzfyAutoPilot.parseCountdownSeconds("Closing in 1s"));
        assertEquals(0, SportzfyAutoPilot.parseCountdownSeconds("Closing..."));
        assertEquals(0, SportzfyAutoPilot.parseCountdownSeconds("closing..."));
        assertEquals(-1, SportzfyAutoPilot.parseCountdownSeconds(""));
        assertEquals(-1, SportzfyAutoPilot.parseCountdownSeconds(null));
        assertEquals(-1, SportzfyAutoPilot.parseCountdownSeconds("Click Here"));
    }

    @Test
    public void qualityOnlyChipDetection() {
        assertTrue(SportzfyAutoPilot.isQualityOnlyChip("Low"));
        assertTrue(SportzfyAutoPilot.isQualityOnlyChip("High"));
        assertTrue(SportzfyAutoPilot.isQualityOnlyChip("Auto"));
        assertTrue(SportzfyAutoPilot.isQualityOnlyChip("720p"));
        assertTrue(SportzfyAutoPilot.isQualityOnlyChip("1080p"));

        assertFalse(SportzfyAutoPilot.isQualityOnlyChip("SP - 1"));
        assertFalse(SportzfyAutoPilot.isQualityOnlyChip("SP - 2"));
        assertFalse(SportzfyAutoPilot.isQualityOnlyChip("Server 1"));
        assertFalse(SportzfyAutoPilot.isQualityOnlyChip("English HD"));
    }
}
