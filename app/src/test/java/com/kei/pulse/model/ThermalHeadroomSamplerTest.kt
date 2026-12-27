package com.kei.pulse.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ThermalHeadroomSamplerTest {
    @Test fun `calls are rate limited and the last value is reused between them`() {
        var calls = 0
        val s = ThermalHeadroomSampler { calls++; 0.8f }
        assertEquals(0.8f, s.sample(0)!!, 0f)
        assertEquals(0.8f, s.sample(500)!!, 0f)
        assertEquals(1, calls)
        s.sample(1_200)
        assertEquals(2, calls)
    }

    @Test fun `NaN keeps the last good value for a while, then reports null`() {
        var v = 0.9f
        val s = ThermalHeadroomSampler { v }
        assertEquals(0.9f, s.sample(0)!!, 0f)
        v = Float.NaN
        assertEquals(0.9f, s.sample(2_000)!!, 0f)
        assertNull(s.sample(ThermalHeadroomSampler.STALE_MS + 1_000))
    }

    @Test fun `an unsupported device never yields a value`() {
        assertNull(ThermalHeadroomSampler { Float.NaN }.sample(0))
        assertNull(ThermalHeadroomSampler { Float.POSITIVE_INFINITY }.sample(0))
        assertNull(ThermalHeadroomSampler { Float.NEGATIVE_INFINITY }.sample(0))
        assertNull(ThermalHeadroomSampler { -0.1f }.sample(0))
        assertNull(ThermalHeadroomSampler { error("boom") }.sample(0))
    }

    @Test fun `two readers in one window share one platform call with the shared forecast`() {
        val seconds = mutableListOf<Int>()
        val s = ThermalHeadroomSampler { seconds += it; 0.9f }
        assertEquals(0.9f, s.sample(5_000)!!, 0f) // fan Hold
        assertEquals(0.9f, s.sample(5_000)!!, 0f) // THERMAL_BUDGET rail
        assertEquals(listOf(10), seconds)
    }

    @Test fun `dashboard colour fraction is calm at 0_8, mid at 1_0 and hot from 1_4`() {
        assertEquals(0.25f, ThermalHeadroomSampler.meterFraction(0.8f), 1e-6f)
        assertEquals(0.5f, ThermalHeadroomSampler.meterFraction(1.0f), 1e-6f)
        assertEquals(1f, ThermalHeadroomSampler.meterFraction(1.6f), 0f)
    }

    @Test fun `thermal load is the headroom as a whole percent`() {
        assertEquals(94, ThermalHeadroomSampler.loadPercent(0.94f))
        assertEquals(120, ThermalHeadroomSampler.loadPercent(1.2f))
    }
}
