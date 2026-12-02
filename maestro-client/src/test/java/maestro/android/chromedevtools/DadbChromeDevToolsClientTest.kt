package maestro.android.chromedevtools

import com.google.common.truth.Truth.assertThat
import dadb.AdbShellResponse
import dadb.AdbStream
import dadb.Dadb
import dadb.InstallResult
import dadb.SyncResult
import dadb.UninstallResult
import maestro.TreeNode
import maestro.android.AndroidDeviceConnection
import okio.Buffer
import okio.Pipe
import okio.Sink
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import java.io.File
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.time.Duration
import java.util.Base64
import java.util.concurrent.CountDownLatch

class DadbChromeDevToolsClientTest {

    // OkHttp builds `InetSocketAddress(InetAddress, port)` from the Dns result;
    // `AdbSocket.connect()` then reads `endpoint.hostString` to build
    // `dadb.open("localabstract:<host>")`, so the webview socket name MUST
    // survive the round-trip through DummyDns.
    @Test
    fun `DummyDns preserves the original hostname through OkHttp's InetSocketAddress`() {
        val hostname = "webview_devtools_remote_25535"

        val resolved = DummyDns().lookup(hostname).single()
        val socketAddr = InetSocketAddress(resolved, 9222)

        assertThat(socketAddr.hostString).isEqualTo(hostname)
    }

    // ── only the on-screen app's sockets are queried ──

    @Test
    fun `a frozen socket of another app does not block the on-screen app's webview`() {
        // Another app's process loaded a WebView and was then frozen in the background: its socket is
        // listed (first) but never answers. Queried in turn, it used up the whole augmentation budget
        // and the on-screen app's WebView was never read.
        val frozen = NeverRespondingStream()
        val opened = mutableListOf<String>()
        val streams = ArrayDeque<() -> AdbStream>(listOf(
            { CannedHttpStream(httpResponse(webViewListing("/devtools/page/2"))) },
            { WebSocketServerStream(HEALTHY_NODE_RESPONSE) },
        ))
        val dadb = FakeDadb(
            onShell = shellWith(
                sockets = listOf("webview_devtools_remote_111", "webview_devtools_remote_222"),
                processes = mapOf(111 to "com.other.app", 222 to "com.example.app"),
            ),
            onOpen = { destination ->
                synchronized(opened) { opened += destination }
                if (destination == "localabstract:webview_devtools_remote_111") frozen
                else streams.removeFirst()()
            },
        )

        val nodes = try {
            // A generous step bound, so only skipping the frozen socket can finish in time.
            clientOver(dadb, stepTimeoutMillis = 30_000).use { client ->
                assertTimeoutPreemptively<List<TreeNode>>(Duration.ofSeconds(5)) {
                    client.getWebViewTreeNodes(setOf("com.example.app"))
                }
            }
        } finally {
            frozen.release()
        }

        assertThat(nodes).containsExactly(TreeNode(attributes = mutableMapOf("text" to "Hello WebView")))
        assertThat(opened).doesNotContain("localabstract:webview_devtools_remote_111")
    }

    @Test
    fun `sockets of other apps are not opened, but every process of the owning package is`() {
        val dadb = FakeDadb(
            onShell = shellWith(
                sockets = listOf(
                    "webview_devtools_remote_111", // the app's main process
                    "webview_devtools_remote_222", // one of its private processes
                    "webview_devtools_remote_666", // a global process named under the package
                    "webview_devtools_remote_333", // another app
                    "webview_devtools_remote_444", // a package whose name merely starts the same
                    "webview_devtools_remote_555", // a process that has since exited
                ),
                processes = mapOf(
                    111 to "com.example.app",
                    222 to "com.example.app:web",
                    666 to "com.example.app.web",
                    333 to "com.other.app",
                    444 to "com.example.apptwo",
                ),
            ),
            onOpen = { error("no socket is opened by discovery") },
        )

        val sockets = clientOver(dadb).use { client ->
            client.discoverWebViewSockets(setOf("com.example.app"))
        }

        assertThat(sockets).containsExactly(
            "webview_devtools_remote_111",
            "webview_devtools_remote_222",
            "webview_devtools_remote_666",
        )
    }

    @Test
    fun `an on-screen WebView with no socket of its package is warned about once`() {
        // A process named outside its package is not recognised. Its WebView then silently falls back
        // to the native hierarchy, so the miss must be visible in the log, once rather than per fetch.
        val dadb = FakeDadb(
            onShell = shellWith(
                sockets = listOf("webview_devtools_remote_111"),
                processes = mapOf(111 to "shared.process"),
            ),
            onOpen = { error("no socket is opened by discovery") },
        )

        val warnings = capturingWarnings {
            clientOver(dadb).use { client ->
                repeat(3) { assertThat(client.discoverWebViewSockets(setOf("com.example.app"))).isEmpty() }
            }
        }

        assertThat(warnings).hasSize(1)
        assertThat(warnings.single()).contains("com.example.app")
        assertThat(warnings.single()).contains("shared.process")
    }

    @Test
    fun `skipping other apps' sockets is not warned about`() {
        val dadb = FakeDadb(
            onShell = shellWith(
                sockets = listOf("webview_devtools_remote_111", "webview_devtools_remote_222"),
                processes = mapOf(111 to "com.other.app", 222 to "com.example.app"),
            ),
            onOpen = { error("no socket is opened by discovery") },
        )

        val warnings = capturingWarnings {
            clientOver(dadb).use { client -> client.discoverWebViewSockets(setOf("com.example.app")) }
        }

        assertThat(warnings).isEmpty()
    }

    @Test
    fun `when no process name can be resolved at all, every socket is kept`() {
        // An unreadable /proc (or a failed lookup) says nothing about ownership. Dropping every socket
        // would switch WebView capture off for the session, so fall back to querying them all.
        val dadb = FakeDadb(
            onShell = shellWith(
                sockets = listOf("webview_devtools_remote_111", "webview_devtools_remote_222"),
                processes = emptyMap(),
            ),
            onOpen = { error("no socket is opened by discovery") },
        )

        val sockets = clientOver(dadb).use { client -> client.discoverWebViewSockets(setOf("com.example.app")) }

        assertThat(sockets).containsExactly("webview_devtools_remote_111", "webview_devtools_remote_222")
    }

    @Test
    fun `a socket whose name carries no pid is kept, as its owner cannot be told`() {
        val dadb = FakeDadb(
            onShell = shellWith(
                sockets = listOf("webview_devtools_remote_111", "webview_devtools_remote_unknown"),
                processes = mapOf(111 to "com.other.app"),
            ),
            onOpen = { error("no socket is opened by discovery") },
        )

        val warnings = capturingWarnings {
            val sockets = clientOver(dadb).use { client -> client.discoverWebViewSockets(setOf("com.example.app")) }
            assertThat(sockets).containsExactly("webview_devtools_remote_unknown")
        }

        assertThat(warnings).isEmpty()
    }

    @Test
    fun `process names are looked up once per process, not on every fetch`() {
        // Hierarchy fetches repeat many times a second; a second shell call on each would double the
        // adb traffic for nothing, as a live process keeps its name.
        var sockets = listOf("webview_devtools_remote_111", "webview_devtools_remote_222")
        val lookups = mutableListOf<Set<Int>>()
        val dadb = FakeDadb(
            onShell = shellWith(
                sockets = { sockets },
                processes = mapOf(111 to "com.example.app", 222 to "com.other.app", 333 to "com.example.app:web"),
                lookups = lookups,
            ),
            onOpen = { error("no socket is opened by discovery") },
        )

        clientOver(dadb).use { client ->
            repeat(3) {
                assertThat(client.discoverWebViewSockets(setOf("com.example.app"))).containsExactly("webview_devtools_remote_111")
            }
            sockets = sockets + "webview_devtools_remote_333"
            assertThat(client.discoverWebViewSockets(setOf("com.example.app")))
                .containsExactly("webview_devtools_remote_111", "webview_devtools_remote_333")
        }

        assertThat(lookups).containsExactly(setOf(111, 222), setOf(333)).inOrder()
    }

    @Test
    fun `a pid that leaves and returns is looked up again`() {
        // The kernel can reuse a pid for an unrelated process; once its socket has gone, a cached name
        // must not outlive it.
        var sockets = listOf("webview_devtools_remote_111")
        val lookups = mutableListOf<Set<Int>>()
        val dadb = FakeDadb(
            onShell = shellWith(
                sockets = { sockets },
                processes = mapOf(111 to "com.example.app"),
                lookups = lookups,
            ),
            onOpen = { error("no socket is opened by discovery") },
        )

        clientOver(dadb).use { client ->
            client.discoverWebViewSockets(setOf("com.example.app"))
            sockets = emptyList()
            client.discoverWebViewSockets(setOf("com.example.app"))
            sockets = listOf("webview_devtools_remote_111")
            client.discoverWebViewSockets(setOf("com.example.app"))
        }

        assertThat(lookups).containsExactly(setOf(111), setOf(111)).inOrder()
    }

    @Test
    fun `a WebView in a process named outside its package is found by uid`() {
        // The case name matching cannot see: `android:process="org.example.webworker"`. The process
        // runs under its package's uid, so it is still the package's socket; another app's is not.
        val dadb = FakeDadb(
            onShell = shellWith(
                sockets = listOf("webview_devtools_remote_111", "webview_devtools_remote_222"),
                processes = mapOf(111 to "org.example.webworker", 222 to "com.other.app"),
                uids = mapOf(111 to 10123, 222 to 10200),
                packageUids = mapOf("com.example.app" to 10123, "com.other.app" to 10200),
            ),
            onOpen = { error("no socket is opened by discovery") },
        )

        val warnings = capturingWarnings {
            val sockets = clientOver(dadb).use { client -> client.discoverWebViewSockets(setOf("com.example.app")) }
            assertThat(sockets).containsExactly("webview_devtools_remote_111")
        }

        assertThat(warnings).isEmpty()
    }

    @Test
    fun `a package's process in a work profile is found by its app id`() {
        // uid = userId * 100000 + appId: the same app in user 10 runs as 1010123, while pm reports 10123.
        val dadb = FakeDadb(
            onShell = shellWith(
                sockets = listOf("webview_devtools_remote_111"),
                processes = mapOf(111 to "org.example.webworker"),
                uids = mapOf(111 to 1010123),
                packageUids = mapOf("com.example.app" to 10123),
            ),
            onOpen = { error("no socket is opened by discovery") },
        )

        val sockets = clientOver(dadb).use { client -> client.discoverWebViewSockets(setOf("com.example.app")) }

        assertThat(sockets).containsExactly("webview_devtools_remote_111")
    }

    @Test
    fun `only pm's exact package line gives a package its uid`() {
        // `pm list packages -U com.example.app` also lists `com.example.app.two`; taking its uid would
        // claim that app's sockets for this package.
        val dadb = FakeDadb(
            onShell = shellWith(
                sockets = listOf("webview_devtools_remote_111"),
                processes = mapOf(111 to "org.example.other"),
                uids = mapOf(111 to 10500),
                packageUids = mapOf("com.example.app.two" to 10500),
            ),
            onOpen = { error("no socket is opened by discovery") },
        )

        val sockets = clientOver(dadb).use { client -> client.discoverWebViewSockets(setOf("com.example.app")) }

        assertThat(sockets).isEmpty()
    }

    @Test
    fun `each package's uid is looked up once, whether pm lists it or not`() {
        val pmLookups = mutableListOf<List<String>>()
        val dadb = FakeDadb(
            onShell = shellWith(
                sockets = listOf("webview_devtools_remote_111"),
                processes = mapOf(111 to "org.example.webworker"),
                uids = mapOf(111 to 10123),
                packageUids = mapOf("com.example.app" to 10123),
                pmLookups = pmLookups,
            ),
            onOpen = { error("no socket is opened by discovery") },
        )

        clientOver(dadb).use { client ->
            repeat(3) { client.discoverWebViewSockets(setOf("com.example.app", "com.not.installed")) }
        }

        assertThat(pmLookups).hasSize(1)
        assertThat(pmLookups.single()).containsExactly("com.example.app", "com.not.installed")
    }

    @Test
    fun `a timed-out package uid lookup falls back to process names and is retried`() {
        // A slow pm must cost only the uid match for that fetch, not the capture, and must not leave the
        // package marked as having no uid.
        // Counted on arrival: the stalled call stays asleep on an abandoned worker past the test's end.
        val pmCalls = java.util.concurrent.atomic.AtomicInteger()
        val answer = shellWith(
            sockets = listOf("webview_devtools_remote_111", "webview_devtools_remote_222"),
            processes = mapOf(111 to "com.example.app", 222 to "org.example.webworker"),
            uids = mapOf(111 to 10123, 222 to 10123),
            packageUids = mapOf("com.example.app" to 10123),
        )
        val dadb = FakeDadb(
            onShell = { command ->
                if (command.contains("pm list packages") && pmCalls.incrementAndGet() == 1) Thread.sleep(2_000)
                answer(command)
            },
            onOpen = { error("no socket is opened by discovery") },
        )

        clientOver(dadb, stepTimeoutMillis = 300).use { client ->
            assertThat(client.discoverWebViewSockets(setOf("com.example.app"))).containsExactly("webview_devtools_remote_111")
            assertThat(client.discoverWebViewSockets(setOf("com.example.app")))
                .containsExactly("webview_devtools_remote_111", "webview_devtools_remote_222")
        }

        assertThat(pmCalls.get()).isEqualTo(2)
    }

    @Test
    fun `a malformed package name never reaches the shell`() {
        // Package names come from the device's hierarchy and are interpolated into the pm command.
        val pmLookups = mutableListOf<List<String>>()
        val dadb = FakeDadb(
            onShell = shellWith(
                sockets = listOf("webview_devtools_remote_111"),
                processes = mapOf(111 to "com.example.app"),
                pmLookups = pmLookups,
            ),
            onOpen = { error("no socket is opened by discovery") },
        )

        clientOver(dadb).use { client -> client.discoverWebViewSockets(setOf("com.example.app; reboot")) }

        assertThat(pmLookups).isEmpty()
    }

    @Test
    fun `with no known owner every socket is queried, as before`() {
        val dadb = FakeDadb(
            onShell = shellWith(
                sockets = listOf("webview_devtools_remote_111", "webview_devtools_remote_222"),
                processes = emptyMap(),
            ),
            onOpen = { error("no socket is opened by discovery") },
        )

        val sockets = clientOver(dadb).use { client -> client.discoverWebViewSockets(emptySet()) }

        assertThat(sockets).containsExactly("webview_devtools_remote_111", "webview_devtools_remote_222")
    }

    // WARN-and-above messages the client logs (through the `maestro.Maestro` logger) while [block] runs.
    private fun capturingWarnings(block: () -> Unit): List<String> {
        val messages = java.util.Collections.synchronizedList(mutableListOf<String>())
        val appender = object : org.apache.logging.log4j.core.appender.AbstractAppender(
            "capture-warnings", null, null, true, org.apache.logging.log4j.core.config.Property.EMPTY_ARRAY,
        ) {
            override fun append(event: org.apache.logging.log4j.core.LogEvent) {
                if (event.level.isMoreSpecificThan(org.apache.logging.log4j.Level.WARN)) {
                    messages += event.message.formattedMessage
                }
            }
        }
        val logger = org.apache.logging.log4j.LogManager.getLogger("maestro.Maestro") as org.apache.logging.log4j.core.Logger
        // Without a test config Log4j2 logs at ERROR only, which would drop the warning before the appender.
        val previousLevel = logger.level
        appender.start()
        logger.addAppender(appender)
        logger.level = org.apache.logging.log4j.Level.WARN
        try {
            block()
        } finally {
            logger.level = previousLevel
            logger.removeAppender(appender)
            appender.stop()
        }
        return messages.toList()
    }

    // Answers socket discovery (`cat /proc/net/unix`) with [sockets]; the owner lookup with each pid's
    // uid ([uids], blank when absent) and /proc/<pid>/cmdline, the process name NUL-terminated (pids
    // missing from [processes] read as empty, like a process that has exited); and `pm list packages -U`
    // from [packageUids], with pm's substring matching. Each lookup's pids are appended to [lookups],
    // each package uid lookup's names to [pmLookups].
    private fun shellWith(
        sockets: List<String>,
        processes: Map<Int, String>,
        lookups: MutableList<Set<Int>> = mutableListOf(),
        uids: Map<Int, Int> = emptyMap(),
        packageUids: Map<String, Int> = emptyMap(),
        pmLookups: MutableList<List<String>> = mutableListOf(),
    ): (String) -> AdbShellResponse = shellWith({ sockets }, processes, lookups, uids, packageUids, pmLookups)

    // As above, with the socket listing re-read on every discovery, so a test can change it between fetches.
    private fun shellWith(
        sockets: () -> List<String>,
        processes: Map<Int, String>,
        lookups: MutableList<Set<Int>>,
        uids: Map<Int, Int> = emptyMap(),
        packageUids: Map<String, Int> = emptyMap(),
        pmLookups: MutableList<List<String>> = mutableListOf(),
    ): (String) -> AdbShellResponse = { command ->
        val loopArgs = { command.substringAfter("for p in ").substringBefore(";").trim().split(" ") }
        when {
            command.contains("/proc/net/unix") -> socketListing(*sockets().toTypedArray())
            command.contains("pm list packages -U") -> {
                val names = loopArgs()
                synchronized(pmLookups) { pmLookups += names }
                AdbShellResponse(
                    names.joinToString("") { name ->
                        packageUids.filterKeys { it.contains(name) }.entries.joinToString("") { (pkg, uid) -> "package:$pkg uid:$uid\n" }
                    },
                    "",
                    0,
                )
            }
            command.contains("cmdline") -> {
                val pids = loopArgs().map { it.toInt() }
                synchronized(lookups) { lookups += pids.toSet() }
                AdbShellResponse(
                    pids.joinToString("") { pid -> "pid:$pid uid:${uids[pid] ?: ""}\n${processes[pid]?.let { "$it\u0000" } ?: ""}\n" },
                    "",
                    0,
                )
            }
            else -> error("unexpected shell command: $command")
        }
    }

    private fun clientOver(dadb: Dadb, stepTimeoutMillis: Long = 500): DadbChromeDevToolsClient =
        DadbChromeDevToolsClient(AndroidDeviceConnection.forTest(dadb = dadb), stepTimeoutMillis)

    private fun httpResponse(body: String): String {
        return "HTTP/1.1 200 OK\r\n" +
            "Content-Type: application/json\r\n" +
            "Content-Length: ${body.encodeToByteArray().size}\r\n" +
            "Connection: close\r\n" +
            "\r\n" +
            body
    }

    private fun webViewListing(pagePath: String): String =
        """[{"description":"{\"attached\":true,\"empty\":false,\"height\":600,\"screenX\":0,\"screenY\":0,\"visible\":true,\"width\":400}","webSocketDebuggerUrl":"ws://127.0.0.1$pagePath"}]"""

    private class CannedHttpStream(response: String) : AdbStream {
        override val source = Buffer().writeUtf8(response)
        override val sink = Buffer()
        override fun close() = Unit
    }

    /**
     * A minimal websocket server over a fake adb stream: answers the HTTP upgrade handshake,
     * then pushes [responsePayload] as a single unmasked text frame. The client's own frames are
     * absorbed unparsed; only the handshake headers are read (for the key).
     */
    private class WebSocketServerStream(responsePayload: String) : AdbStream {
        private val request = Pipe(1024L * 1024)
        private val response = Pipe(1024L * 1024)

        override val source = response.source.buffer()
        override val sink = request.sink.buffer()

        override fun close() = Unit

        init {
            Thread {
                val reader = request.source.buffer()
                var key = ""
                while (true) {
                    val line = reader.readUtf8LineStrict()
                    if (line.isEmpty()) break
                    if (line.startsWith("Sec-WebSocket-Key:", ignoreCase = true)) {
                        key = line.substringAfter(':').trim()
                    }
                }
                val accept = Base64.getEncoder().encodeToString(
                    MessageDigest.getInstance("SHA-1")
                        .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray())
                )
                val payload = responsePayload.encodeToByteArray()
                check(payload.size <= 0xFFFF) { "fixture encodes at most 16-bit frame lengths" }
                val out = response.sink.buffer()
                out.writeUtf8("HTTP/1.1 101 Switching Protocols\r\n")
                out.writeUtf8("Upgrade: websocket\r\n")
                out.writeUtf8("Connection: Upgrade\r\n")
                out.writeUtf8("Sec-WebSocket-Accept: $accept\r\n")
                out.writeUtf8("\r\n")
                out.writeByte(0x81) // FIN + text frame
                if (payload.size < 126) {
                    out.writeByte(payload.size)
                } else {
                    out.writeByte(126) // 16-bit extended length follows
                    out.writeShort(payload.size)
                }
                out.write(payload)
                out.flush()
                out.close()
            }.apply {
                isDaemon = true
                start()
            }
        }
    }

    private class FakeDadb(
        private val onShell: (String) -> AdbShellResponse = { error("shell not stubbed") },
        private val onOpen: (String) -> AdbStream = { error("open not stubbed") },
    ) : Dadb {
        override fun open(destination: String): AdbStream = onOpen(destination)
        override fun supportsFeature(feature: String): Boolean = true
        override fun shell(command: String): AdbShellResponse = onShell(command)
        override fun install(file: File, vararg options: String): InstallResult = error("install not stubbed")
        override fun uninstall(packageName: String): UninstallResult = error("uninstall not stubbed")
        override fun pull(dst: File, remotePath: String): SyncResult = error("pull not stubbed")
        override fun pull(sink: Sink, remotePath: String): SyncResult = error("pull not stubbed")
        override fun push(src: File, remotePath: String, mode: Int, lastModifiedMs: Long): SyncResult =
            error("push not stubbed")
        override fun close() {}
        override fun toString() = "fake-serial"
    }

    private class NeverRespondingStream : AdbStream {
        private val latch = CountDownLatch(1)

        override val source = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long {
                latch.await()
                return -1L
            }

            override fun timeout(): Timeout = Timeout.NONE

            override fun close() = Unit
        }.buffer()

        override val sink = Buffer()

        override fun close() = Unit

        fun release() = latch.countDown()
    }

    /** A `cat /proc/net/unix` response listing one abstract socket row per name. */
    private fun socketListing(vararg names: String) = AdbShellResponse(
        names.joinToString("") { "0000000000000000: 00000002 00000000 00010000 0001 01 54321 @$it\n" },
        "",
        0,
    )

    private companion object {
        const val HEALTHY_NODE_RESPONSE =
            """{"id":1,"result":{"result":{"type":"object","value":{"attributes":{"text":"Hello WebView"},"children":[]}}}}"""
    }
}
