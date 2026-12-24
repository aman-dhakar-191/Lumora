package com.aman.lumora.agent

import org.junit.Assert.assertEquals
import org.junit.Test

class AgentVideoTest {
    @Test
    fun framesSitInTheMiddleOfEvenSlices() {
        assertEquals(listOf(1_000L, 3_000L, 5_000L, 7_000L), AgentVideo.frameTimes(0, 8_000, 4))
        assertEquals(listOf(11_000L, 13_000L), AgentVideo.frameTimes(10_000, 14_000, 2))
    }

    @Test
    fun clockLabels() {
        assertEquals("0:07", AgentVideo.clock(7_400))
        assertEquals("0:07.4", AgentVideo.clock(7_400, tenths = true))
        assertEquals("1:02:03", AgentVideo.clock(3_723_000))
    }

    @Test
    fun sheetColumns() {
        assertEquals(2, AgentVideo.columns(4))
        assertEquals(3, AgentVideo.columns(5))
        assertEquals(3, AgentVideo.columns(6))
        assertEquals(4, AgentVideo.columns(8))
    }
}
