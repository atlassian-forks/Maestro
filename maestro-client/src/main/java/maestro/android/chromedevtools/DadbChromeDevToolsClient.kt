package maestro.android.chromedevtools

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES
import com.fasterxml.jackson.databind.type.TypeFactory
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import maestro.DeviceConnectionException
import maestro.Maestro
import maestro.TreeNode
import maestro.android.AdbSocketFactory
import maestro.android.AndroidDeviceConnection
import maestro.android.boundedAdbCall
import maestro.android.newAdbIoExecutor
import maestro.utils.HttpClient
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.use
import org.slf4j.LoggerFactory
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.system.measureTimeMillis

private data class RuntimeResponse<T>(
    val result: RemoteObject<T>
)

private data class RemoteObject<T>(
    val type: String,
    val value: T,
)

data class WebViewInfo(
    val socketName: String,
    val webSocketDebuggerUrl: String,
    val visible: Boolean,
    val attached: Boolean,
    val empty: Boolean,
    val screenX: Int,
    val screenY: Int,
    val width: Int,
    val height: Int,
)

private data class WebViewResponse(
    val description: String,
    val webSocketDebuggerUrl: String,
)

private data class WebViewDescription(
    val visible: Boolean,
    val attached: Boolean,
    val empty: Boolean,
    val screenX: Int,
    val screenY: Int,
    val width: Int,
    val height: Int,
)

private data class DevToolsResponse<T>(
    val id: Int,
    val result: T,
)

// `getByAddress(hostname, bytes)` preserves the hostname through OkHttp's
// `InetSocketAddress`, so `AdbSocketFactory` opens `localabstract:<webview-socket>`
// instead of `localabstract:localhost` (which `getLoopbackAddress()` would yield).
internal class DummyDns : Dns {
    override fun lookup(hostname: String) = listOf(
        java.net.InetAddress.getByAddress(hostname, byteArrayOf(127, 0, 0, 1))
    )
}

class DadbChromeDevToolsClient internal constructor(
    private val connection: AndroidDeviceConnection,
    private val stepTimeoutMillis: Long,
) : ChromeDevToolsClient {

    constructor(connection: AndroidDeviceConnection) : this(connection, 5_000L)

    private val adbIoExecutor = newAdbIoExecutor()

    private val json = jacksonObjectMapper().configure(FAIL_ON_UNKNOWN_PROPERTIES, false)

    // Package sets already warned about by socketsOwnedBy, so the warning is not repeated every fetch.
    private val warnedUnownedPackages: MutableSet<Set<String>> = ConcurrentHashMap.newKeySet()

    // pid -> process name of the WebView devtools sockets last discovered; see processNamesOf.
    private val processNameCache = ConcurrentHashMap<Int, String>()

    private val okhttp = HttpClient.build("DadbChromeDevToolsClient").newBuilder()
        .socketFactory(AdbSocketFactory { host, _ -> connection.open("localabstract:$host") })
        .dns(DummyDns())
        .build()

    private val script = Maestro::class.java.getResourceAsStream("/maestro-web.js")?.let {
        it.bufferedReader().use { br ->
            br.readText()
        }
    } ?: error("Could not read maestro web script")

    override fun close() {
        okhttp.dispatcher.executorService.shutdown()
        okhttp.connectionPool.evictAll()
        okhttp.cache?.close()
        adbIoExecutor.shutdown()
    }

    override fun getWebViewTreeNodes(ownerPackages: Set<String>): List<TreeNode> {
        return getWebViewInfos(ownerPackages)
            .filter { it.visible }
            .mapNotNull { info ->
                try {
                    evaluateScript<RuntimeResponse<TreeNode>>(info.socketName, info.webSocketDebuggerUrl, "$script; maestro.viewportX = ${info.screenX}; maestro.viewportY = ${info.screenY}; maestro.viewportWidth = ${info.width}; maestro.viewportHeight = ${info.height}; window.maestro.getContentDescription();").result.value
                } catch (e: DeviceConnectionException) {
                    // The websocket's socket is opened via the OkHttp socketFactory → connection.open(...),
                    // so a device connection failure (unreachable / unauthorized) surfaces here
                    // (makeSingleWebsocketRequest unwraps the async ExecutionException). Propagate it;
                    // don't degrade a dead/unauthorized device to "no webviews".
                    throw e
                } catch (e: IOException) {
                    logger.warn("Failed to retrieve WebView hierarchy from chrome devtools: ${info.socketName} ${info.webSocketDebuggerUrl}", e)
                    null
                }
            }
    }

    inline fun <reified T> evaluateScript(socketName: String, webSocketDebuggerUrl: String, script: String) = makeRequest<T>(
        socketName = socketName,
        webSocketDebuggerUrl = webSocketDebuggerUrl,
        method = "Runtime.evaluate",
        params = mapOf(
            "expression" to script,
            "returnByValue" to true,
        ),
    )

    inline fun <reified T> makeRequest(socketName: String, webSocketDebuggerUrl: String, method: String, params: Any?): T {
        val resultTypeReference = object : TypeReference<T>() {}
        return makeRequest(resultTypeReference, socketName, webSocketDebuggerUrl, method, params)
    }

    fun <T> makeRequest(resultTypeReference: TypeReference<T>, socketName: String, webSocketDebuggerUrl: String, method: String, params: Any?): T {
        val request = json.writeValueAsString(mapOf("id" to 1, "method" to method, "params" to params))
        val url = webSocketDebuggerUrl.replace("ws", "http").toHttpUrl().newBuilder()
            .host(socketName)
            .build()
        val response = makeSingleWebsocketRequest(url, request)
        return try {
            val resultType = TypeFactory.defaultInstance().constructType(resultTypeReference)
            val responseType = TypeFactory.defaultInstance()
                .constructParametricType(DevToolsResponse::class.java, resultType)
            json.readValue<DevToolsResponse<T>>(response, responseType).result
        } catch (e: JsonProcessingException) {
            throw IOException("Failed to parse DOM snapshot: $response", e)
        }
    }

    private inline fun <T> degradeTo(fallback: T, message: String, block: () -> T): T =
        try {
            block()
        } catch (e: DeviceConnectionException) {
            throw e
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw e
        } catch (e: TimeoutException) {
            logger.warn(message, e)
            fallback
        } catch (e: IOException) {
            // A cancelled read parked in okhttp surfaces here as an InterruptedIOException with the
            // flag set; propagate it so the capture stops. A socket-timeout wedge is the same type but
            // leaves the flag clear, so it still degrades.
            if (Thread.interrupted()) {
                Thread.currentThread().interrupt()
                throw e
            }
            logger.warn(message, e)
            fallback
        }

    fun getWebViewInfos(ownerPackages: Set<String> = emptySet()): List<WebViewInfo> {
        val socketNames = degradeTo(emptySet(), "Failed to discover WebView devtools sockets. Skipping WebView capture.") {
            discoverWebViewSockets(ownerPackages)
        }
        return socketNames.flatMap { socketName ->
            degradeTo(emptyList(), "Failed to list WebViews on $socketName. Skipping this socket.") {
                getWebViewInfos(socketName)
            }
        }
    }

    fun makeSingleWebsocketRequest(url: HttpUrl, message: String): String {
        val future = CompletableFuture<String>()
        val ws = okhttp.newWebSocket(
            Request.Builder()
                .url(url)
                .build(),
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    future.complete(text)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    future.completeExceptionally(t)
                }
            }
        )
        ws.send(message)
        val response = try {
            future.get(5, TimeUnit.SECONDS)
        } catch (_: TimeoutException) {
            throw TimeoutException("Timed out waiting for websocket response")
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
        ws.close(1000, null)
        return response
    }

    private fun getWebViewInfos(socketName: String): List<WebViewInfo> {
        val url = "http://$socketName/json"

        val call = okhttp.newCall(Request.Builder()
            .url(url)
            .header("Host", "localhost:9222") // Expected by devtools server
            .build())

        val response = try {
            call.execute()
        } catch (e: DeviceConnectionException) {
            // call.execute() opens its socket via the OkHttp socketFactory → connection.open(...), so a
            // device connection failure (unreachable / unauthorized) surfaces here. Propagate it; don't
            // degrade a dead/unauthorized device to an empty list.
            throw e
        } catch (e: IOException) {
            logger.error("IOException while getting WebView info from $url. Defaulting to empty list.", e)
            return emptyList()
        }

        if (response.code != 200) {
            logger.error("Request to get WebView infos failed with code ${response.code}. Defaulting to empty list.")
            return emptyList()
        }

        val body = response.body?.string() ?: throw IllegalStateException("No body found")

        return try {
            json.readValue<List<WebViewResponse>>(body).mapNotNull { parsed ->
                // Description is empty for eg. service workers
                if (parsed.description.isBlank()) return@mapNotNull null
                val description = json.readValue(parsed.description, WebViewDescription::class.java)
                WebViewInfo(
                    socketName = socketName,
                    webSocketDebuggerUrl = parsed.webSocketDebuggerUrl,
                    visible = description.visible,
                    attached = description.attached,
                    empty = description.empty,
                    screenX = description.screenX,
                    screenY = description.screenY,
                    width = description.width,
                    height = description.height,
                )
            }.filter { it.attached && it.visible && !it.empty }
        } catch (e: JsonProcessingException) {
            throw IllegalStateException("Failed to parse WebView chrome dev tools response:\n$body", e)
        }
    }

    private fun getWebViewSocketNames(): Set<String> {
        val response = connection.shell("cat /proc/net/unix")
        if (response.exitCode != 0) {
            throw IllegalStateException("Failed get WebView socket names. Command 'cat /proc/net/unix' failed: ${response.allOutput}")
        }
        return response.allOutput.trim().lines().mapNotNull { line ->
            line.split(Regex("\\s+")).lastOrNull()?.takeIf { it.startsWith(WEB_VIEW_SOCKET_PREFIX) }?.substring(1)
        }.toSet()
    }

    // The devtools sockets to query: all of them when [ownerPackages] is empty (owners unknown),
    // otherwise only those owned by one of the packages.
    internal fun discoverWebViewSockets(ownerPackages: Set<String>): Set<String> {
        val discovered = getWebViewSocketNames()
        // No sockets means no live pid is cached any more; see processNamesOf.
        if (discovered.isEmpty()) processNameCache.clear()
        if (ownerPackages.isEmpty() || discovered.isEmpty()) return discovered
        return socketsOwnedBy(discovered, ownerPackages)
    }

    // Every app with a debuggable WebView listens on `webview_devtools_remote_<pid>`, including apps in
    // the background. Querying one whose process the cached-app freezer has stopped never answers, and
    // the sockets are queried in turn, so that one socket uses up the whole augmentation budget and the
    // app under test's WebView is never read. Each socket also costs an adb stream OPEN, the operation
    // that intermittently wedges the transport on API 36 (#3419). So keep only the sockets owned by a
    // process of a package whose WebView is on screen: the package's main process (`com.example`), its
    // private processes (`com.example:web`) and global processes named under it (`com.example.web`).
    //
    // Trade-offs: a global process named outside the package (`android:process="other.name"`), or a
    // process shared with another package through sharedUserId, is not recognised, so its WebView is not
    // inspected; that miss is logged at warn. A package whose name extends another with a dot
    // (`com.example.two` under `com.example`) is queried too, which only costs one extra socket. Both are
    // preferred to querying every app's sockets.
    //
    // Where the owner cannot be determined at all, the socket is kept, as before this filter: a socket
    // name without a pid suffix, or every socket when the lookup resolves no process name (an unreadable
    // /proc, say). A socket whose process alone is missing while others resolve has exited, and is
    // dropped; it could not have answered.
    private fun socketsOwnedBy(socketNames: Set<String>, packages: Set<String>): Set<String> {
        val pidBySocket = socketNames.mapNotNull { name ->
            name.removePrefix(WEB_VIEW_SOCKET_NAME_PREFIX).toIntOrNull()?.let { name to it }
        }.toMap()
        val unattributable = socketNames - pidBySocket.keys
        val processNames = processNamesOf(pidBySocket.values.toSet())
        if (pidBySocket.isNotEmpty() && processNames.isEmpty()) {
            logger.debug("Could not resolve the processes behind {}; querying every WebView devtools socket", socketNames)
            return socketNames
        }
        val owned = pidBySocket.filterValues { pid ->
            val process = processNames[pid] ?: return@filterValues false
            packages.any { process == it || process.startsWith("$it:") || process.startsWith("$it.") }
        }.keys + unattributable
        if (owned.isEmpty()) {
            // A WebView of these packages is on screen, yet none of its processes has a devtools socket:
            // most likely a process name the filter does not recognise. Without this line the capture
            // silently falls back to the native hierarchy. Warned once per package set, as hierarchy
            // fetches repeat many times a second.
            if (warnedUnownedPackages.add(packages)) {
                logger.warn(
                    "A WebView of {} is on screen, but no devtools socket belongs to a process of that package; " +
                        "its content will not be inspected. Skipped sockets and their processes: {}",
                    packages,
                    pidBySocket.mapValues { (_, pid) -> processNames[pid] ?: "exited" },
                )
            }
        } else if (owned.size < socketNames.size) {
            logger.debug("Skipping WebView devtools sockets not owned by {}: {}", packages, socketNames - owned)
        }
        return owned
    }

    // pid -> process name for [pids], looking up only pids not already cached, so a screen that keeps
    // the same WebView processes costs no shell call beyond discovery. A pid's name is fixed while its
    // process lives, and its socket goes with it; evicting every pid no longer discovered means a pid
    // the kernel reuses later is looked up afresh. Unresolved pids are not cached.
    private fun processNamesOf(pids: Set<Int>): Map<Int, String> {
        processNameCache.keys.retainAll(pids)
        val unknown = pids - processNameCache.keys
        if (unknown.isNotEmpty()) processNameCache.putAll(getProcessNames(unknown))
        return pids.mapNotNull { pid -> processNameCache[pid]?.let { pid to it } }.toMap()
    }

    // pid -> process name, from /proc/<pid>/cmdline (the process name, NUL-terminated). Pids only
    // reach the command as Ints, so nothing from the device is interpolated into it.
    private fun getProcessNames(pids: Set<Int>): Map<Int, String> {
        val command = "for p in ${pids.joinToString(" ")}; do echo \"$PID_MARKER\$p\"; cat /proc/\$p/cmdline 2>/dev/null; echo; done"
        val response = boundedAdbCall(adbIoExecutor, stepTimeoutMillis, "WebView socket owner lookup") {
            connection.shell(command)
        }
        val names = mutableMapOf<Int, String>()
        var pid: Int? = null
        response.output.lines().forEach { line ->
            if (line.startsWith(PID_MARKER)) {
                pid = line.removePrefix(PID_MARKER).trim().toIntOrNull()
            } else {
                val name = line.substringBefore('\u0000').trim()
                val owner = pid
                if (owner != null && name.isNotEmpty()) names.putIfAbsent(owner, name)
                pid = null
            }
        }
        return names
    }

    companion object {
        private const val WEB_VIEW_SOCKET_PREFIX = "@webview_devtools_remote_"
        private const val WEB_VIEW_SOCKET_NAME_PREFIX = "webview_devtools_remote_"
        private const val PID_MARKER = "pid:"

        private val logger = LoggerFactory.getLogger(Maestro::class.java)
    }
}