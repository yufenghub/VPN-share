package dev.shizzi

import org.junit.Assert.assertEquals
import org.junit.Test

class TrafficTest {

    @Test
    fun `rate scales byte delta by actual elapsed milliseconds`() {
        val speed = Traffic.rate(
            previous = Traffic(up = 1_000, down = 500_000),
            current = Traffic(up = 3_500, down = 2_500_000),
            elapsedMs = 2_000,
        )
        assertEquals(Traffic(up = 1_250, down = 1_000_000), speed)
        assertEquals("1.3 KB/s", Traffic.formatSpeed(speed.up))
        assertEquals("1.0 MB/s", Traffic.formatSpeed(speed.down))
    }

    @Test
    fun `rate clamps counter resets and invalid elapsed times to zero`() {
        assertEquals(
            Traffic(0, 0),
            Traffic.rate(Traffic(up = 500, down = 1_000), Traffic(up = 100, down = 200), elapsedMs = 1_000),
        )
        assertEquals(
            Traffic(0, 0),
            Traffic.rate(Traffic(up = 0, down = 0), Traffic(up = 500, down = 1_000), elapsedMs = 0),
        )
        assertEquals("0 B/s", Traffic.formatSpeed(0))
        assertEquals("0 B/s", Traffic.formatSpeed(-100))
    }
}
