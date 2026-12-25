package dev.xstreamka.ccsessions.core

import com.google.gson.JsonObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.time.Instant
import java.util.Optional
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.stream.Stream

class AcpClientTest {
    private val process = StubProcess()
    private val updates = LinkedBlockingQueue<Pair<String, JsonObject>>()
    private val permissions = LinkedBlockingQueue<Pair<JsonObject, (String?) -> Unit>>()
    private val exits = LinkedBlockingQueue<String>()
    private val client = AcpClient(
        process,
        onUpdate = { id, update -> updates.add(id to update) },
        onPermission = { params, reply -> permissions.add(params to reply) },
        onExit = { exits.add(it) },
    )

    @After
    fun finish() {
        process.writeGate.countDown()
        process.destroyGate.countDown()
        client.close()
        assertTrue(process.stopped.await(3, SECONDS))
    }

    @Test
    fun framesUtf8AndMatchesOutOfOrderResponsesAcrossUpdates() {
        val params = JsonObject().apply { addProperty("text", "строка\n🚀 <tag>") }
        val first = client.request("session/prompt", params, 0)
        client.notify("session/cancel", JsonObject())
        val second = client.request("session/load", JsonObject())
        val request = process.read()
        assertEquals("session/prompt", request.str("method"))
        assertEquals(params, request.obj("params"))
        val notification = process.read()
        assertEquals("session/cancel", notification.str("method"))
        assertFalse(notification.has("id"))
        val a = request.get("id")
        val b = process.read().get("id")
        assertNotEquals(a, b)
        process.send("""{"id":"$a","result":{"wrong":true}}""")
        process.send("""{"method":"unknown"}""")
        process.send("""{"method":"session/request_permission","params":{}}""")
        process.send("""{"method":"session/update","params":{"sessionId":"s","update":{"msg":"один"}}}""")
        process.send("""{"method":"session/update","params":{"sessionId":"s","update":{"msg":"два"}}}""")
        process.send("""{"id":$b,"result":{"load":true}}""")
        assertTrue(second.get(3, SECONDS).bool("load"))
        assertFalse(first.isDone)
        assertTrue(permissions.isEmpty())
        assertEquals(listOf("s" to "один", "s" to "два"), updates.map { it.first to it.second.str("msg") })
        process.send("""{"id":$a,"result":{"stopReason":"end_turn"}}""")
        assertEquals("end_turn", first.get(3, SECONDS).str("stopReason"))
        assertTrue(process.written.isEmpty())
    }

    @Test
    fun activeWriterFailsWithSessionInUseWithoutExposingServerText() {
        val pending = client.request("session/load", JsonObject())
        val id = process.read().get("id")
        process.send(
            """{"id":$id,"error":{"code":-32600,"message":"secret message","data":""" +
                """{"reason":"thread_active_writer","threadId":"s","details":"secret details"}}}"""
        )
        val failure = pending.failure()
        assertTrue(failure is AcpSessionInUseException)
        assertEquals(I18n.msg("chat.acp.sessionInUse"), failure.message)
    }

    @Test
    fun invalidRequestWithoutExactActiveWriterReasonRemainsGeneric() {
        for (data in listOf("", ""","data":{"reason":"thread_active_writer "}""")) {
            val pending = client.request("session/load", JsonObject())
            val id = process.read().get("id")
            process.send("""{"id":$id,"error":{"code":-32600,"message":"thread_active_writer"$data}}""")
            val failure = pending.failure()
            assertEquals(IOException::class.java, failure.javaClass)
            assertEquals(I18n.msg("chat.acp.rpcError", "-32600"), failure.message)
        }
    }

    @Test
    fun permissionRequiresExplicitChoiceAndUsesSeparateRequestIds() {
        val pending = client.request("session/prompt", JsonObject(), 0)
        val id = process.read().get("id")
        process.send("""{"id":$id,"method":"session/request_permission","params":$options}""")
        val (params, reply) = permissions.next()
        assertEquals(parseObject(options), params)
        process.send("""{"id":"other","method":"fs/read_text_file"}""")
        val error = process.read()
        assertEquals("other", error.str("id"))
        assertEquals(-32601L, error.obj("error")!!.long("code"))
        assertFalse(pending.isDone)
        reply("once")
        reply(null)
        val answer = process.read()
        assertEquals(id, answer.get("id"))
        assertEquals(parseObject("""{"outcome":"selected","optionId":"once"}"""), answer.outcome())
        process.send("""{"id":$id,"result":{}}""")
        assertEquals(JsonObject(), pending.get(3, SECONDS))
        assertTrue(process.written.isEmpty())
    }

    @Test
    fun cancelledInvalidAndInjectedChoicesCannotGrantPermission() {
        for ((n, choice) in listOf(null, "unlisted", "7").withIndex()) {
            process.send("""{"id":"p$n","method":"session/request_permission","params":$options}""")
            val (params, reply) = permissions.next()
            params.arr("options")!!.add(parseObject("""{"optionId":"unlisted"}"""))
            reply(choice)
            reply("once")
            val response = process.read()
            assertEquals("p$n", response.str("id"))
            assertEquals(parseObject("""{"outcome":"cancelled"}"""), response.outcome())
        }
        client.notify("end", JsonObject())
        assertEquals("end", process.read().str("method"))
    }

    @Test
    fun simultaneousCallersKeepAllFramesAndUniqueIds() {
        val batches = List(4) { group ->
            CompletableFuture.supplyAsync {
                List(40) { n ->
                    val name = "$group/$n"
                    name to client.request(name, JsonObject())
                }
            }
        }
        val requests = batches.flatMap { it.get(3, SECONDS) }
        val frames = List(requests.size) { process.read() }
        assertEquals(requests.size, frames.map { it.get("id") }.toSet().size)
        for (frame in frames.reversed()) {
            process.send("""{"id":${frame.get("id")},"result":{"name":"${frame.str("method")}"}}""")
        }
        for ((name, future) in requests) assertEquals(name, future.get(3, SECONDS).str("name"))
    }

    @Test
    fun timeoutIgnoresLateReplyAndSkipsExpiredWrites() {
        val prompt = client.request("session/prompt", JsonObject(), 0)
        val id = process.read().get("id")
        val slow = client.request("slow", JsonObject(), 1)
        val slowId = process.read().get("id")
        process.writeGate = CountDownLatch(1)
        client.notify("blocked", JsonObject())
        val queued = client.request("expired", JsonObject(), 1)
        val cancelled = client.request("cancelled", JsonObject())
        cancelled.cancel(false)
        assertTrue(slow.failure() is TimeoutException)
        assertTrue(queued.failure() is TimeoutException)
        process.writeGate.countDown()
        assertEquals("blocked", process.read().str("method"))
        process.send("""{"id":$slowId,"result":{}}""")
        val next = client.request("next", JsonObject())
        val nextId = process.read().get("id")
        process.send("""{"id":$nextId,"error":{"code":-32602,"message":"secret","data":"secret"}}""")
        val reason = next.failure().message!!
        assertFalse(reason.contains("secret"))
        assertFalse(prompt.isDone)
        process.send("""{"id":$id,"result":{}}""")
        assertEquals(JsonObject(), prompt.get(3, SECONDS))
        assertTrue(exits.isEmpty())
    }

    @Test
    fun stderrIsDrainedAndUnexpectedExitFailsAllPendingRequestsOnce() {
        val pending = List(3) { client.request("session/prompt", JsonObject(), 0) }
        repeat(3) { process.read() }
        CompletableFuture.runAsync {
            process.stderr.write("secret".repeat(100_000).toByteArray())
            process.stderr.flush()
        }.get(3, SECONDS)
        process.exit(17)
        val reason = exits.next()
        assertTrue(reason.isNotBlank())
        assertFalse(reason.contains("secret"))
        for (future in pending) assertEquals(reason, future.failure().message)
        client.close()
        assertTrue(client.request("closed", JsonObject()).isCompletedExceptionally)
        assertTrue(exits.isEmpty())
    }

    @Test
    fun processExitIsObservedEvenIfThePipeRemainsOpen() {
        val pending = client.request("session/prompt", JsonObject(), 0)
        process.read()
        process.exit(12, closePipes = false)
        assertEquals(exits.next(), pending.failure().message)
    }

    @Test
    fun finalMultibyteFrameIsReadBeforeEof() {
        val pending = client.request("session/load", JsonObject())
        val id = process.read().get("id")
        val text = "🚀й".repeat(5000)
        process.stdout.write("""{"jsonrpc":"2.0","id":$id,"result":{"text":"$text"}}""".toByteArray())
        process.exit(0)
        assertEquals(text, pending.get(3, SECONDS).str("text"))
        assertEquals(I18n.msg("chat.acp.exit", "0"), exits.next())
    }

    @Test
    fun malformedFrameFailsWithoutEchoingTheInput() {
        val pending = client.request("initialize", JsonObject())
        process.read()
        process.stdout.write("secret!\n".toByteArray())
        process.stdout.flush()
        assertEquals(I18n.msg("chat.acp.invalid"), exits.next())
        assertFalse(pending.failure().message!!.contains("secret"))
    }

    @Test
    fun writeFailureDoesNotExposeStreamContents() {
        process.failWrites = true
        val pending = client.request("initialize", JsonObject())
        val reason = exits.next()
        assertFalse(reason.contains("secret"))
        assertEquals(reason, pending.failure().message)
        assertTrue(process.stopped.await(3, SECONDS))
    }

    @Test
    fun oversizedLineFailsBeforeNewlineOrEof() {
        val pending = client.request("initialize", JsonObject())
        process.read()
        val block = ByteArray(8192) { 'x'.code.toByte() }
        repeat(4096) { process.stdout.write(block) }
        process.stdout.write(1)
        process.stdout.flush()
        assertEquals(exits.next(), pending.failure().message)
    }

    @Test
    fun shutdownDoesNotQueryAlreadyUnloadedSettings() {
        val pending = client.request("session/prompt", JsonObject(), 0)
        process.read()
        val previous = I18n.localeProvider
        val calls = AtomicInteger()
        try {
            I18n.localeProvider = { calls.incrementAndGet(); java.util.Locale.ROOT }
            client.close()
            assertTrue(pending.failure() is IOException)
            assertTrue(client.request("late", JsonObject()).failure() is IOException)
            assertTrue(process.stopped.await(3, SECONDS))
            assertEquals(0, calls.get())
        } finally {
            I18n.localeProvider = previous
        }
    }

    @Test
    fun closeDoesNotWaitForWritesOrProcessTermination() {
        process.writeGate = CountDownLatch(1)
        process.destroyGate = CountDownLatch(1)
        val pending = client.request("session/prompt", JsonObject(), 0)
        assertTrue(process.writing.await(3, SECONDS))
        CompletableFuture.runAsync { client.close() }.get(1, SECONDS)
        client.close()
        assertTrue(process.destroying.await(3, SECONDS))
        assertTrue(client.request("late", JsonObject()).isCompletedExceptionally)
        client.notify("late", JsonObject())
        process.destroyGate.countDown()
        process.writeGate.countDown()
        assertTrue(process.stopped.await(3, SECONDS))
        pending.failure()
        assertEquals(1, process.destroyCalls.get())
        assertTrue(exits.isEmpty())
    }

    @Test
    fun cleanupDoesNotDependOnPendingCallbacksAndStopsTheChildBeforeTheAdapter() {
        val pending = client.request("session/prompt", JsonObject(), 0)
        process.read()
        val release = CountDownLatch(1)
        val child = StubChild()
        process.children = listOf(child)
        pending.whenComplete { _, _ -> release.await() }
        try {
            client.close()
            assertTrue(process.stopped.await(1, SECONDS))
            assertFalse(process.childAliveAtDestroy)
            assertFalse(child.isAlive)
        } finally {
            release.countDown()
        }
        pending.failure()
        assertTrue(exits.isEmpty())
    }

    @Test
    fun adapterCrashStopsOnlyPreviouslyObservedChildrenWithTheSameStartTime() {
        val pending = client.request("session/prompt", JsonObject(), 0)
        process.read()
        val orphan = StubChild()
        val reused = StubChild(43)
        val unknown = StubChild(44).apply { started = null }
        process.scanGate = CountDownLatch(1)
        process.children = listOf(orphan, reused, unknown)
        try {
            // Первый снимок уже сохранён. Заблокированный второй обход не должен задержать onExit.
            assertTrue(process.scans.await(3, SECONDS))
            process.children = emptyList()
            reused.started = Instant.ofEpochSecond(2)
            process.exit(17, closePipes = false)
            val reason = exits.next()
            assertEquals(I18n.msg("chat.acp.exit", "17"), reason)
            assertEquals(reason, pending.failure().message)
        } finally {
            process.scanGate.countDown()
        }
        assertTrue(process.cleaned.await(3, SECONDS))
        assertFalse(orphan.isAlive)
        assertTrue(reused.isAlive)
        assertTrue(unknown.isAlive)
        assertEquals(0, process.destroyCalls.get())
    }

    private val options = """{"sessionId":"s","toolCall":{"title":"test"},"options":[{"optionId":"once"},{"optionId":7}]}"""

    private fun JsonObject.outcome() = obj("result")!!.obj("outcome")!!

    private fun CompletableFuture<*>.failure(): Throwable =
        assertThrows(ExecutionException::class.java) { get(3, SECONDS) }.cause!!

    private fun <T> LinkedBlockingQueue<T>.next(): T = checkNotNull(poll(3, SECONDS))

    private class StubChild(private val id: Long = 42L) : ProcessHandle {
        @Volatile var started: Instant? = Instant.ofEpochSecond(1)
        @Volatile private var alive = true
        override fun isAlive() = alive
        override fun destroy(): Boolean { alive = false; return true }
        override fun destroyForcibly() = destroy()
        override fun supportsNormalTermination() = true
        override fun pid() = id
        override fun compareTo(other: ProcessHandle) = pid().compareTo(other.pid())
        override fun children(): Stream<ProcessHandle> = Stream.empty()
        override fun descendants(): Stream<ProcessHandle> = Stream.empty()
        override fun parent() = throw UnsupportedOperationException()
        override fun info() = object : ProcessHandle.Info {
            override fun startInstant() = Optional.ofNullable(started)
            override fun command() = throw UnsupportedOperationException()
            override fun commandLine() = throw UnsupportedOperationException()
            override fun arguments() = throw UnsupportedOperationException()
            override fun totalCpuDuration() = throw UnsupportedOperationException()
            override fun user() = throw UnsupportedOperationException()
        }
        override fun onExit() = throw UnsupportedOperationException()
    }

    /** Оба канала вывода ограничены, как у процесса с заполненными каналами ОС. */
    private inner class StubProcess : Process() {
        private val input = PipedInputStream(64 * 1024)
        private val error = PipedInputStream(8192)
        val stdout = PipedOutputStream(input)
        val stderr = PipedOutputStream(error)
        val written = LinkedBlockingQueue<String>()
        val writing = CountDownLatch(1)
        val destroying = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val destroyCalls = AtomicInteger()
        @Volatile var writeGate = CountDownLatch(0)
        @Volatile var destroyGate = CountDownLatch(0)
        @Volatile var failWrites = false
        @Volatile var children = emptyList<StubChild>()
        @Volatile var scanGate = CountDownLatch(0)
        val scans = CountDownLatch(2)
        val cleaned = CountDownLatch(1)
        var childAliveAtDestroy = false
        private var code = 0
        private val output = object : ByteArrayOutputStream() {
            override fun close() = cleaned.countDown()

            override fun flush() {
                writing.countDown()
                writeGate.await()
                if (failWrites) throw IOException("secret")
                written.add(toString(Charsets.UTF_8))
                reset()
            }
        }

        fun send(body: String) {
            stdout.write(("{\"jsonrpc\":\"2.0\"," + body.drop(1) + "\r\n").toByteArray())
            stdout.flush()
        }

        fun read(): JsonObject {
            val frame = written.next()
            assertTrue(frame.endsWith("\n"))
            assertEquals(1, frame.count { it == '\n' })
            val message = parseObject(frame)!!
            assertEquals("2.0", message.str("jsonrpc"))
            return message
        }

        override fun getInputStream() = input
        override fun getErrorStream() = error
        override fun getOutputStream(): ByteArrayOutputStream = output
        override fun descendants(): Stream<ProcessHandle> {
            val snapshot = children
            if (snapshot.isEmpty()) throw UnsupportedOperationException()
            scans.countDown()
            if (scans.count == 0L) scanGate.await()
            return snapshot.stream().map { it }
        }
        override fun waitFor(): Int { stopped.await(); return code }
        override fun exitValue(): Int = if (stopped.count == 0L) code else throw IllegalThreadStateException()

        fun exit(value: Int, closePipes: Boolean = true) {
            code = value
            stopped.countDown()
            if (closePipes) {
                stdout.close()
                stderr.close()
            }
        }

        override fun destroy() {
            childAliveAtDestroy = children.any { it.isAlive }
            destroyCalls.incrementAndGet()
            destroying.countDown()
            destroyGate.await()
            exit(0)
        }
    }
}
