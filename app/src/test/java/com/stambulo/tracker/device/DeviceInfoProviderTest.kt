package com.stambulo.tracker.device

import org.junit.Assert.assertNull
import org.junit.Test

class DeviceInfoProviderTest {
    @Test
    fun `invalid battery data returns null`() {
        assertNull(DeviceInfoProvider.calculateBatteryLevel(-1, 100))
        assertNull(DeviceInfoProvider.calculateBatteryLevel(10, 0))
        assertNull(DeviceInfoProvider.calculateBatteryLevel(10, -1))
    }
}
