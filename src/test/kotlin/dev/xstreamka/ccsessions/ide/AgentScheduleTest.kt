package dev.xstreamka.ccsessions.ide

import org.junit.Assert.assertEquals
import org.junit.Test

class AgentScheduleTest {
    @Test fun firstUseAndClockRollbackDoNotBlockUpdates() {
        assertEquals(0L, nextAgentCheck(0, 1234))
        assertEquals(0L, nextAgentCheck(1235, 1234))
    }

    @Test fun restartingTheIdeDoesNotResetTheInterval() {
        val last = 1_800_000_000_000L
        assertEquals(86_400_000L, nextAgentCheck(last, last))
        assertEquals(1L, nextAgentCheck(last, last + 86_399_999))
        assertEquals(0L, nextAgentCheck(last, last + 86_400_000))
        assertEquals(0L, nextAgentCheck(last, last + 90_000_000))
    }
}
