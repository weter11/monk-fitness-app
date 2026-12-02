package com.monkfitness.app.character

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DriverTelemetryTest {

    @Test
    fun `a reading names the backend, the GPU and the Vulkan version`() {
        val line = DriverRuntime.format("Adreno (TM) 735", "1.3.128", 1)

        assertEquals("driver=system gpu=Adreno_(TM)_735 vk_api=1.3.128 vk_level=1", line)
    }

    @Test
    fun `a reading without a GPU or a version still parses`() {
        val line = DriverRuntime.format(null, null, null)

        assertEquals("driver=system", line)
        assertFalse(line.contains("gpu="))
        assertFalse(line.contains("vk_api="))
    }

    @Test
    fun `the renderer string is one token, so a log line stays one line`() {
        val line = DriverRuntime.format("Mali-G715 MC10", null, null)

        assertTrue(line.split(' ').none { it.isEmpty() })
        assertTrue(line.contains("gpu=Mali-G715_MC10"))
    }
}
