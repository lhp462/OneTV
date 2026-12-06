package com.onetv.core.player

import com.onetv.model.AutoFrameRateMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayRefreshRateMatcherTest {

    private fun mode(id: Int, hz: Float, w: Int = 3840, h: Int = 2160) =
        DisplayModeCandidate(id, w, h, hz)

    @Test
    fun matches25FpsTo100HzOver50HzOnModernHighRefreshTv() {
        val active60 = mode(1, 60f)
        val modes = listOf(
            active60,
            mode(2, 120f),
            mode(3, 100f),
            mode(4, 50f),
            mode(5, 24f)
        )
        val picked = DisplayRefreshRateMatcher.selectBestMode(
            videoFps = 25.0f,
            activeMode = active60,
            supportedModes = modes,
            afrMode = AutoFrameRateMode.ALWAYS
        )
        assertNotNull(picked)
        assertEquals(100f, picked!!.refreshRate, 0.01f)
        assertEquals(4, DisplayRefreshRateMatcher.integerMultiplierOrZero(25f, 100f))
    }

    @Test
    fun matches25FpsTo50HzOnStandard60Hz50HzTv() {
        val active60 = mode(1, 59.94f, 1920, 1080)
        val modes = listOf(
            active60,
            mode(2, 50.0f, 1920, 1080),
            mode(3, 23.976f, 1920, 1080)
        )
        val picked = DisplayRefreshRateMatcher.selectBestMode(
            videoFps = 25.0f,
            activeMode = active60,
            supportedModes = modes,
            afrMode = AutoFrameRateMode.ALWAYS
        )
        assertNotNull(picked)
        assertEquals(50.0f, picked!!.refreshRate, 0.01f)
    }

    @Test
    fun keepsActive120HzWhenAlreadyExactIntegerMultipleOf24Fps() {
        val active120 = mode(1, 120.0f)
        val modes = listOf(active120, mode(2, 60f), mode(3, 24f))
        val picked = DisplayRefreshRateMatcher.selectBestMode(
            videoFps = 24.0f,
            activeMode = active120,
            supportedModes = modes,
            afrMode = AutoFrameRateMode.ALWAYS
        )
        assertNull(picked)
        assertEquals(5, DisplayRefreshRateMatcher.integerMultiplierOrZero(24f, 120f))
    }

    @Test
    fun matches23976FpsToExact23976HzOr11988HzAndNeverSwitchesResolution() {
        val active4k60 = mode(1, 60f, 3840, 2160)
        val modes = listOf(
            active4k60,
            mode(2, 23.976f, 1920, 1080), // different resolution -> must be ignored!
            mode(3, 23.976f, 3840, 2160),
            mode(4, 119.88f, 3840, 2160)
        )
        val picked = DisplayRefreshRateMatcher.selectBestMode(
            videoFps = 23.976f,
            activeMode = active4k60,
            supportedModes = modes,
            afrMode = AutoFrameRateMode.ALWAYS
        )
        assertNotNull(picked)
        assertEquals(3840, picked!!.physicalWidth)
        assertEquals(119.88f, picked.refreshRate, 0.02f)
    }

    @Test
    fun seamlessModeOnlySwitchesWithinSeamlessRefreshGroup() {
        val active60 = mode(1, 60f)
        val modes = listOf(active60, mode(2, 50f), mode(3, 100f))
        // When only 60/120 are seamless (50 & 100 require HDMI resync), SEAMLESS returns null
        val noSwitch = DisplayRefreshRateMatcher.selectBestMode(
            videoFps = 25f,
            activeMode = active60,
            supportedModes = modes,
            afrMode = AutoFrameRateMode.SEAMLESS,
            seamlessRefreshRates = listOf(60f, 120f)
        )
        assertNull(noSwitch)

        // When 100Hz IS in the seamless group (e.g. HDMI 2.1 QMS / 120Hz OLED), SEAMLESS picks 100Hz!
        val seamlessPick = DisplayRefreshRateMatcher.selectBestMode(
            videoFps = 25f,
            activeMode = active60,
            supportedModes = modes,
            afrMode = AutoFrameRateMode.SEAMLESS,
            seamlessRefreshRates = listOf(60f, 100f, 120f)
        )
        assertNotNull(seamlessPick)
        assertEquals(100f, seamlessPick!!.refreshRate, 0.01f)
    }

    @Test
    fun singleModeFirmwareReturnsNullAndClearHudMessage() {
        val active = mode(3, 59.94006f, 1920, 1080)
        val picked = DisplayRefreshRateMatcher.selectBestMode(
            videoFps = 25.0f,
            activeMode = active,
            supportedModes = listOf(active),
            afrMode = AutoFrameRateMode.ALWAYS
        )
        assertNull(picked)
        val hud = DisplayRefreshRateMatcher.formatHudSummary(
            videoFps = 25.0f,
            displayHz = 59.94f,
            sameResModeCount = 1,
            afrMode = AutoFrameRateMode.SEAMLESS
        )
        assertTrue(hud.contains("固件仅暴露单刷新率"))
    }
}
