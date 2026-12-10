package com.kei.pulse.model

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class FanSweepTest {
    @Test fun `the sweep powers the fan on before the first duty write and writes plain duties`() = runBlocking {
        val ev = mutableListOf<String>()
        val samples = FanSweep.run(
            steps = listOf(20, 50, 100), period = 50000,
            powerOn = { ev += "on" }, writeDuty = { ev += "duty$it" }, settle = {}, readRpm = { 3000 },
        )
        assertEquals(listOf("on", "duty10000", "duty25000", "duty50000"), ev)
        assertEquals(listOf(20, 50, 100), samples.map { it.percent })
    }
}
