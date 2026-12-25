package dev.xstreamka.ccsessions.ide

import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

class TerminalCallbackTest {
    @Test
    fun unloadingLeavesTerminalAliveAndIgnoresLaterCompletion() {
        val owner = Job()
        val tab = Job()
        val watch = CodexCommandWatch("codex", tab)
        var calls = 0
        TerminalCallback(owner) { calls++ }.onCompletion(tab)
        TerminalCallback(owner) { calls++ }.onCompletion(watch.done)

        owner.cancel()
        watch.done.complete(Unit) // dispose слушателя Codex
        assertTrue(tab.isActive)
        assertTrue(tab.children.none())
        TerminalCallback(owner) { calls++ }.onCompletion(tab)
        tab.cancel()
        assertEquals(0, calls)
    }

    @Test
    fun bothImmediateAndLaterCompletionReleaseTheSubscription() {
        val owner = Job()
        val tab = Job()
        var calls = 0
        TerminalCallback(owner) { calls++ }.onCompletion(tab)
        tab.complete()
        assertEquals(1, calls)
        TerminalCallback(owner) { calls++ }.onCompletion(tab)
        assertEquals(2, calls)
        assertTrue(owner.children.none())
    }

    @Test
    fun unloadingCancelsBothCloseTimers() = withScheduler { scheduler ->
        val owner = Job()
        val tab = Job()
        var calls = 0
        TerminalCallback(owner) { calls++ }.afterClose(tab, scheduler, 60_000, 60_000)
        tab.cancel()
        assertEquals(2, scheduler.queue.size)
        owner.cancel()
        assertTrue(scheduler.queue.isEmpty())
        assertEquals(0, calls)
    }

    @Test
    fun closeCompletesOnceWhetherExitOrTimeoutWins() = withScheduler { scheduler ->
        val owner = Job()
        for (exit in listOf(true, false)) {
            val tab = Job()
            var calls = 0
            val callback = TerminalCallback(owner) { calls++ }
            callback.afterClose(tab, scheduler, 0, if (exit) 60_000 else 0)
            if (exit) tab.cancel()
            scheduler.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(1, calls)
            assertTrue(owner.children.none())
            assertTrue(scheduler.queue.isEmpty())
            tab.cancel()
            callback.run()
            assertEquals(1, calls)
        }
    }

    private fun withScheduler(test: (ScheduledThreadPoolExecutor) -> Unit) {
        val scheduler = ScheduledThreadPoolExecutor(1)
        scheduler.removeOnCancelPolicy = true
        try {
            test(scheduler)
        } finally {
            scheduler.shutdownNow()
        }
    }
}
