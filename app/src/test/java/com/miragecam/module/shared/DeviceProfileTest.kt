package com.miragecam.module.shared

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceProfileTest {

    @Test
    fun detectsBudgetMediaTekDevice() {
        val profile = DeviceProfile.detect(
            device = "rosemary_p",
            model = "2207117BPG",
            product = "rosemary_p_global",
            hardware = "mt6785",
            board = "rosemary_p",
            socModel = "MT6785",
            manufacturer = "Xiaomi"
        )
        assertEquals(DeviceTier.BUDGET, profile.tier)
        assertEquals(20, profile.recommendedFps)
        assertEquals(2048, profile.maxJpegEdgePx)
        assertEquals(1080, profile.maxVideoEdgePx)
        assertTrue(profile.isMediaTek)
        assertFalse(profile.isQualcomm)
        assertTrue(profile.hasAggressiveBgLimits)
    }

    @Test
    fun detectsMidRangeQualcommDevice() {
        val profile = DeviceProfile.detect(
            device = "moonstone",
            model = "POCO X5 5G",
            product = "moonstone_p_global",
            hardware = "qcom",
            board = "holi",
            socModel = "SM6375",
            manufacturer = "Xiaomi"
        )
        assertEquals(DeviceTier.MID_RANGE, profile.tier)
        assertEquals(24, profile.recommendedFps)
        assertEquals(2560, profile.maxJpegEdgePx)
        assertEquals(1280, profile.maxVideoEdgePx)
        assertTrue(profile.isQualcomm)
        assertFalse(profile.isMediaTek)
        assertTrue(profile.hasAggressiveBgLimits)
    }

    @Test
    fun detectsFlagshipSnapdragonDevice() {
        val profile = DeviceProfile.detect(
            device = "dm3q",
            model = "Galaxy S23 Ultra",
            product = "dm3qxxx",
            hardware = "qcom",
            board = "kalama",
            socModel = "SM8550",
            manufacturer = "Samsung"
        )
        assertEquals(DeviceTier.FLAGSHIP, profile.tier)
        assertEquals(30, profile.recommendedFps)
        assertEquals(2560, profile.maxJpegEdgePx)
        assertEquals(1440, profile.maxVideoEdgePx)
        assertTrue(profile.isQualcomm)
        assertFalse(profile.hasAggressiveBgLimits)
    }

    @Test
    fun detectsGooglePixelTensorAsFlagship() {
        val profile = DeviceProfile.detect(
            device = "lynx",
            model = "Pixel 7a",
            product = "lynx",
            hardware = "lynx",
            board = "lynx",
            socModel = "Tensor G2",
            manufacturer = "Google"
        )
        assertEquals(DeviceTier.FLAGSHIP, profile.tier)
        assertEquals(30, profile.recommendedFps)
        assertEquals(1440, profile.maxVideoEdgePx)
        assertFalse(profile.hasAggressiveBgLimits)
    }

    @Test
    fun detectsBudgetUnisocAndGenericFallback() {
        val unisoc = DeviceProfile.detect(
            device = "generic_t606",
            model = "Pad 10",
            product = "pad10",
            hardware = "ums9230",
            board = "ums9230",
            socModel = "Unisoc T606",
            manufacturer = "Acme"
        )
        assertEquals(DeviceTier.BUDGET, unisoc.tier)
        assertEquals(20, unisoc.recommendedFps)

        val unknown = DeviceProfile.detect(
            device = "emu64a",
            model = "Android Emulator",
            product = "sdk_gphone64_arm64",
            hardware = "ranchu",
            board = "goldfish_arm64",
            socModel = "",
            manufacturer = "Google"
        )
        assertEquals(DeviceTier.GENERIC, unknown.tier)
        assertEquals(24, unknown.recommendedFps)
        assertEquals(2048, unknown.maxJpegEdgePx)
        assertFalse(unknown.hasAggressiveBgLimits)
    }
}
