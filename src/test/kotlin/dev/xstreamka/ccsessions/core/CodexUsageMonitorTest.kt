package dev.xstreamka.ccsessions.core

import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class CodexUsageMonitorTest {
    private val pool = Executors.newSingleThreadScheduledExecutor()
    private val adapter = Adapter()
    private lateinit var monitor: CodexUsageMonitor
    private val client = AcpClient(adapter, { _, _ -> }, { _, _ -> }, {}, { method, params ->
        monitor.update(method, params)
    })

    @After fun close() {
        if (::monitor.isInitialized) monitor.close()
        client.close()
        pool.shutdownNow()
    }

    private val legacy = """{"authStatus":{"kind":"account","label":"Claude Pro","account":{"name":"Demo"}}}"""
    private val quota = """{"pools":[{"poolId":"plan","meters":[{"window":"PT5H","usedPercent":22}]}]}"""

    @Test fun claudeV1UsesStandardStatusEvenWhenLegacyReportsARefusedAccount() {
        val caps = parseObject("""{"auth":{"status":{}},"quota":{},"_meta":{"authStatus":{}}}""")
        monitor = CodexUsageMonitor(client, caps, pool, {}, ChatAgent.CLAUDE)
        monitor.refresh()
        adapter.reply("auth/status", """{"state":"authenticated","accounts":[
            {"active":true,"name":"Demo","_meta":{"claudeCode":{"kind":"account","plan":"pro"}}}
        ]}""")
        adapter.reply("quota/status", """{"pools":[]}""")
        await { !monitor.state.loading }
        assertEquals(CodexAccount("Demo", "Claude Pro"), monitor.state.account)
        assertTrue(monitor.state.limits.isEmpty())
        adapter.push("quota/status_update", quota)
        await { monitor.state.limits == listOf(CodexLimit(300, 78, null)) }
        adapter.push("auth/status_update", """{"state":"unauthenticated"}""")
        await { monitor.state.account == null }
        monitor.update("_auth/status_update", parseObject(legacy)!!)
        monitor.update("quota/status_update", parseObject(quota)!!)
        assertNull(monitor.state.account)
        assertTrue(monitor.state.limits.isEmpty())
    }

    @Test fun legacyMarkerOnlySupportsNotifications() {
        val caps = parseObject("""{"_meta":{"authStatus":{}}}""")
        monitor = CodexUsageMonitor(client, caps, pool, {}, ChatAgent.CLAUDE)
        monitor.refresh()
        assertFalse(monitor.state.canRefresh)
        monitor.update("_auth/status_update", parseObject(legacy)!!)
        assertEquals(CodexAccount("Demo", "Claude Pro"), monitor.state.account)
        monitor.update("_auth/status_update", parseObject("""{"authStatus":{"kind":"none"}}""")!!)
        assertNull(monitor.state.account)
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(5)
        assertTrue(condition())
    }

    // Обе стороны соединения работают в памяти, процесс адаптера не запускается.
    private inner class Adapter : Process() {
        private val commands = PipedInputStream()
        private val stdin = PipedOutputStream(commands)
        private val reader = commands.bufferedReader()
        private val stdout = PipedInputStream()
        private val events = PipedOutputStream(stdout)
        private val ended = CountDownLatch(1)
        override fun getInputStream() = stdout
        override fun getOutputStream() = stdin
        override fun getErrorStream() = InputStream.nullInputStream()
        override fun waitFor(): Int { ended.await(); return 0 }
        override fun exitValue() = if (ended.count == 0L) 0 else throw IllegalThreadStateException()
        override fun destroy() { ended.countDown(); events.close(); stdin.close() }

        fun reply(method: String, result: String) {
            await { reader.ready() }
            val request = parseObject(reader.readLine())!!
            assertEquals(method, request.str("method"))
            write("""{"jsonrpc":"2.0","id":${request.get("id")},"result":${requireNotNull(parseObject(result))}}""")
        }

        fun push(method: String, params: String) =
            write("""{"jsonrpc":"2.0","method":"$method","params":$params}""")

        private fun write(line: String) {
            events.write((line + "\n").toByteArray())
            events.flush()
        }
    }
}
