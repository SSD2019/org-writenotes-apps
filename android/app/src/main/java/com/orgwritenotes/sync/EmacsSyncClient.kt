package com.orgwritenotes.sync

import android.content.Context
import android.os.Build
import com.orgwritenotes.ink.AudioSketchRecorder
import com.orgwritenotes.ink.HandwritingOcrEngine
import com.orgwritenotes.ink.SvgLayers
import com.orgwritenotes.model.ChecklistItem
import com.orgwritenotes.model.ChecklistState
import com.orgwritenotes.model.OrgBlock
import com.orgwritenotes.model.OrgEmacsTheme
import com.orgwritenotes.model.OrgGalleryItem
import com.orgwritenotes.model.OrgNodeSnapshot
import com.orgwritenotes.model.OrgNodeSummary
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

enum class ConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED_ADB,
    CONNECTED_NETWORK,
    OFFLINE_CACHED,
    ERROR
}

private val mutationIdSequence = AtomicLong(1L)

private data class QueuedMutation(
    val mutationId: Long = mutationIdSequence.getAndIncrement(),
    val method: String,
    val paramsJson: String,
    val nodeId: String = "",
    val fileName: String = "",
    val key: String = "",
    val baseEtag: String = ""
)

/** Builds a queue entry with its dedupe keys extracted once, so the large payload is never re-parsed. */
private fun queuedMutation(method: String, params: JSONObject, json: String = params.toString()) =
    QueuedMutation(
        method = method,
        paramsJson = json,
        nodeId = params.optString("nodeId", "").takeIf { it != "null" }.orEmpty(),
        fileName = params.optString("fileName", "").takeIf { it != "null" }.orEmpty(),
        key = params.optString("key", "").takeIf { it != "null" }.orEmpty(),
        baseEtag = params.optString("baseEtag", "").takeIf { it != "null" }.orEmpty()
    )

private data class PendingInkCommit(
    val nodeId: String,
    val fileName: String,
    val canvasWidth: Int,
    val canvasHeight: Int,
    val exportSvgzBase64Provider: (Boolean) -> String
)

private sealed class ReplayOutcome {
    data class Acked(val result: JSONObject) : ReplayOutcome()
    data class ServerError(val code: Int, val message: String) : ReplayOutcome()
    data object TransportDropped : ReplayOutcome()
}

/**
 * Bidirectional JSON-RPC 2.0 WebSocket client for syncing Org-mode AST blocks
 * and Stylus Labs Write `.svgz` ink canvases with GNU Emacs (`org-writenotes.el`).
 */
class EmacsSyncClient(
    private val scope: CoroutineScope,
    context: Context? = null
) {
    private val appContext: Context? = context?.let { runCatching { it.applicationContext }.getOrDefault(it) }
    private val cacheDir: File? = appContext?.filesDir?.let { File(it, "org_writenotes_cache").apply { mkdirs() } }
    /** D3: Durable cache (snapshots, summaries, known etags, offline queue). Null only in context-less unit tests. */
    private val store: OfflinePersistence? = appContext?.let { OfflineStore(it) }

    private val offlineMutationQueue = ConcurrentLinkedQueue<QueuedMutation>()
    private val queueLock = Any()
    private val replayMutex = Mutex()
    private val queueSeq = AtomicLong(0)
    private val queuePersistLock = Any()
    private var queueWrittenSeq = 0L
    private val cacheLoaded = CompletableDeferred<Unit>()

    private val latestSnapshotToSave = AtomicReference<OrgNodeSnapshot?>(null)
    private val snapshotSaveRunning = AtomicBoolean(false)

    private val knownEtags = ConcurrentHashMap<String, String>()
    private val etagPersistRunning = AtomicBoolean(false)
    private val etagPersistDirty = AtomicBoolean(false)

    private val recoveryJobs = ConcurrentHashMap<String, Job>()
    private val recoveryCommitSeq = AtomicLong(0)
    private val inFlightRecoverySeq = ConcurrentHashMap<String, Long>()
    private val inFlightInkCommits = ConcurrentHashMap<String, MutableSet<Long>>()
    private val recoveryFileLock = Any()

    // Bounded in-memory LRU cache (max 32 entries) for gallery thumbnails & `ink.get` fetches
    private val sketchSvgzCacheLock = Any()
    private val sketchSvgzCache = object : LinkedHashMap<String, String>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > MAX_SKETCH_LRU_ENTRIES
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val incomingMessageDispatcher = Dispatchers.Default.limitedParallelism(1)

    private val httpClient = OkHttpClient.Builder()
        .pingInterval(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    @Volatile private var webSocket: WebSocket? = null
    @Volatile private var sessionEstablished = false
    @Volatile private var authFailed = false

    private val rpcIdGenerator = AtomicInteger(1)
    private val pendingCallbacks = ConcurrentHashMap<Int, (JSONObject) -> Unit>()
    private val pendingErrorCallbacks = ConcurrentHashMap<Int, (Int, String) -> Unit>()
    private val pendingMethods = ConcurrentHashMap<Int, String>()
    private val pendingSentAtMs = ConcurrentHashMap<Int, Long>()
    @Volatile private var rpcTimeoutReaperJob: Job? = null

    /** Bumped per connection attempt so callbacks from a cancelled socket cannot touch newer state. */
    private val connectGeneration = AtomicInteger(0)
    private val commitDebounceJobs = ConcurrentHashMap<String, Job>()
    private val pendingInkCommits = ConcurrentHashMap<String, PendingInkCommit>()

    companion object {
        const val INK_COMMIT_DEBOUNCE_MS = 1200L
        const val PROTOCOL_VERSION = 2
        const val LARGE_SKETCH_BASE64_CHARS = 1_500_000
        private const val MAX_SKETCH_LRU_ENTRIES = 32
        private const val RPC_TIMEOUT_MS = 60_000L
        private const val RPC_REAPER_POLL_MS = 5_000L
        private const val RPC_ERR_DISCONNECTED = -1
        private const val RPC_ERR_TIMEOUT = -2
        private const val RPC_ERR_UNAUTHENTICATED = -32001
        private val RECONNECT_BACKOFF_MS = longArrayOf(1000, 2000, 5000, 10000)
    }

    // --- Auto-reconnect with backoff (D5: paused while app is backgrounded or after auth failure) ---
    @Volatile private var lastConnectArgs: Triple<String, Boolean, String?>? = null
    @Volatile private var reconnectJob: Job? = null
    @Volatile private var reconnectAttempt = 0
    @Volatile var reconnectPaused: Boolean = false
        set(value) {
            field = value
            if (value) reconnectJob?.cancel()
            else if (!authFailed && !isConnectedOrConnecting()) scheduleReconnect(immediate = true)
        }

    /** D5: set by the activity's network callback; only gates non-ADB (network) connections. */
    @Volatile var networkAvailable: Boolean = true
        set(value) {
            field = value
            if (value && !reconnectPaused && !authFailed && !isConnectedOrConnecting()) {
                scheduleReconnect(immediate = true)
            } else if (!value && lastConnectArgs?.second == false) {
                reconnectJob?.cancel()
            }
        }

    private fun scheduleReconnect(immediate: Boolean = false) {
        val args = lastConnectArgs ?: return
        if (reconnectPaused || authFailed || isConnectedOrConnecting()) return
        if (!args.second && !networkAvailable) return
        reconnectJob?.cancel()
        val wait = if (immediate) {
            0L
        } else {
            RECONNECT_BACKOFF_MS[reconnectAttempt.coerceAtMost(RECONNECT_BACKOFF_MS.lastIndex)]
        }
        reconnectAttempt++
        reconnectJob = scope.launch {
            delay(wait)
            if (!reconnectPaused && !authFailed && !isConnectedOrConnecting()) {
                connect(args.first, args.second, args.third)
            }
        }
    }

    private val _connectionState = MutableStateFlow(ConnectionState.DISCONNECTED)
    val connectionState: StateFlow<ConnectionState> = _connectionState

    // B9: Actionable connection error tracking
    private val _lastErrorMessage = MutableStateFlow<String?>(null)
    val lastErrorMessage: StateFlow<String?> = _lastErrorMessage

    private val _nodeSummaries = MutableStateFlow<List<OrgNodeSummary>>(emptyList())
    val nodeSummaries: StateFlow<List<OrgNodeSummary>> = _nodeSummaries

    private val _bufferOutline = MutableStateFlow<List<OrgNodeSummary>>(emptyList())
    val bufferOutline: StateFlow<List<OrgNodeSummary>> = _bufferOutline

    private val _agendaNodes = MutableStateFlow<List<OrgNodeSummary>>(emptyList())
    val agendaNodes: StateFlow<List<OrgNodeSummary>> = _agendaNodes

    private val _searchNodes = MutableStateFlow<List<OrgNodeSummary>>(emptyList())
    val searchNodes: StateFlow<List<OrgNodeSummary>> = _searchNodes
    private val _paletteSearchNodes = MutableStateFlow<List<OrgNodeSummary>>(emptyList())
    /** Command-palette search results, kept apart from the sidebar Search tab's list. */
    val paletteSearchNodes: StateFlow<List<OrgNodeSummary>> = _paletteSearchNodes

    private val _galleryItems = MutableStateFlow<List<OrgGalleryItem>>(emptyList())
    val galleryItems: StateFlow<List<OrgGalleryItem>> = _galleryItems

    private val _pendingSharedImageBytes = MutableStateFlow<ByteArray?>(null)
    val pendingSharedImageBytes: StateFlow<ByteArray?> = _pendingSharedImageBytes

    fun setPendingSharedImageBytes(bytes: ByteArray?) {
        _pendingSharedImageBytes.value = bytes
    }

    fun clearPendingSharedImageBytes() {
        _pendingSharedImageBytes.value = null
    }

    /** Final teardown when the owning activity is destroyed: stop reconnects, drop the socket, and release resources. */
    fun shutdown() {
        reconnectPaused = true
        reconnectJob?.cancel()
        rpcTimeoutReaperJob?.cancel()
        sessionEstablished = false
        // Release the retained native sessions of commits that will never run.
        for (fileName in pendingInkCommits.keys.toList()) {
            pendingInkCommits.remove(fileName)?.let { runCatching { it.exportSvgzBase64Provider(false) } }
        }
        inFlightInkCommits.clear()
        connectGeneration.incrementAndGet()
        webSocket?.cancel()
        webSocket = null
        failPendingRpcs(RPC_ERR_DISCONNECTED, "Disconnected: client shutdown")
        runCatching { store?.close() }
        runCatching { httpClient.connectionPool.evictAll() }
        runCatching { httpClient.dispatcher.executorService.shutdown() }
    }

    fun onAppResumed() {
        val wasPaused = reconnectPaused
        reconnectPaused = false
        if (!wasPaused && !authFailed && !isConnectedOrConnecting() && lastConnectArgs != null) {
            scheduleReconnect(immediate = true)
        }
    }

    private val _emacsTheme = MutableStateFlow(OrgEmacsTheme())
    val emacsTheme: StateFlow<OrgEmacsTheme> = _emacsTheme
    private var userDarkThemeOverride: Boolean? = null

    fun toggleCanvasDarkMode() {
        val current = _emacsTheme.value
        val nextDark = !current.isDark
        userDarkThemeOverride = nextDark
        val nextBg = if (nextDark) {
            val parsedBg = OrgEmacsTheme.parseColorOrNull(current.bgColor)
            if (parsedBg != null && OrgEmacsTheme.isColorDark(parsedBg)) current.bgColor else "#181825"
        } else {
            val parsedBg = OrgEmacsTheme.parseColorOrNull(current.bgColor)
            if (parsedBg != null && !OrgEmacsTheme.isColorDark(parsedBg)) current.bgColor else "#FFFDF8"
        }
        val nextFg = if (nextDark) {
            val parsedFg = OrgEmacsTheme.parseColorOrNull(current.fgColor)
            if (parsedFg != null && !OrgEmacsTheme.isColorDark(parsedFg)) current.fgColor else "#CDD6F4"
        } else {
            val parsedFg = OrgEmacsTheme.parseColorOrNull(current.fgColor)
            if (parsedFg != null && OrgEmacsTheme.isColorDark(parsedFg)) current.fgColor else "#1E293B"
        }
        _emacsTheme.value = current.copy(
            isDark = nextDark,
            bgColor = nextBg,
            fgColor = nextFg
        )
    }

    private fun applyRemoteEmacsTheme(themeObj: JSONObject, isExplicitThemeChange: Boolean) {
        if (isExplicitThemeChange) {
            userDarkThemeOverride = null
        }
        _emacsTheme.value = OrgWireCodec.resolveEmacsTheme(themeObj, userDarkThemeOverride)
    }

    private val _activeSnapshot = MutableStateFlow<OrgNodeSnapshot?>(null)
    val activeSnapshot: StateFlow<OrgNodeSnapshot?> = _activeSnapshot

    private val _zoomedInkBlockTarget = MutableStateFlow<String?>(null)
    val zoomedInkBlockTarget: StateFlow<String?> = _zoomedInkBlockTarget

    private val _pendingOfflineCount = MutableStateFlow(0)
    val pendingOfflineCount: StateFlow<Int> = _pendingOfflineCount

    fun clearZoomedInkBlockTarget() {
        _zoomedInkBlockTarget.value = null
    }

    /**
     * One-tap zero-config connection over `adb reverse tcp:9876 tcp:9876`.
     */
    fun connectAdbUsb(port: Int = 9876) {
        authFailed = false
        reconnectAttempt = 0
        connect(url = "ws://127.0.0.1:$port", isAdb = true)
    }

    /**
     * Connect over LAN / Tailscale / QR code URL (`{"v":1,"url":"ws://...","token":"..."}` or raw `ws://`).
     */
    fun connectNetwork(wsUrlOrQrPayload: String, token: String? = null) {
        authFailed = false
        reconnectAttempt = 0
        val trimmed = wsUrlOrQrPayload.trim()
        if (trimmed.startsWith("{")) {
            runCatching {
                val qr = JSONObject(trimmed)
                val extractedUrl = qr.getString("url")
                val extractedToken = qr.optString("token").takeIf { it.isNotEmpty() && it != "null" }
                connect(url = extractedUrl, isAdb = false, token = extractedToken ?: token)
                return
            }
        }
        connect(url = trimmed, isAdb = false, token = token)
    }

    /** Connect directly from a scanned QR pairing JSON payload. */
    fun connectWithQrPayload(qrPayload: String) {
        connectNetwork(wsUrlOrQrPayload = qrPayload, token = null)
    }

    /** Clears any prior auth-halt or backoff and triggers an immediate connection attempt. */
    fun reconnectNow() {
        authFailed = false
        reconnectAttempt = 0
        val args = lastConnectArgs
        if (args != null) {
            connect(args.first, args.second, args.third)
        } else {
            connectAdbUsb()
        }
    }

    private fun failPendingRpcs(code: Int, reason: String) {
        pendingCallbacks.clear()
        pendingMethods.clear()
        pendingSentAtMs.clear()
        inFlightInkCommits.clear()
        val errorCbs = pendingErrorCallbacks.keys.toList().mapNotNull { pendingErrorCallbacks.remove(it) }
        for (cb in errorCbs) {
            runCatching { cb(code, reason) }
        }
    }

    private fun ensureRpcTimeoutReaperRunning() {
        if (rpcTimeoutReaperJob?.isActive == true) return
        rpcTimeoutReaperJob = scope.launch(Dispatchers.Default) {
            while (pendingSentAtMs.isNotEmpty()) {
                delay(RPC_REAPER_POLL_MS)
                val now = System.currentTimeMillis()
                for ((id, sentAt) in pendingSentAtMs.entries.toList()) {
                    if (now - sentAt >= RPC_TIMEOUT_MS) {
                        if (pendingSentAtMs.remove(id, sentAt)) {
                            val method = pendingMethods.remove(id) ?: "rpc"
                            pendingCallbacks.remove(id)
                            AppLogger.w("SyncClient", "RPC #$id ($method) timed out after ${RPC_TIMEOUT_MS}ms")
                            pendingErrorCallbacks.remove(id)?.let { cb ->
                                runCatching { cb(RPC_ERR_TIMEOUT, "RPC '$method' timed out after 60s") }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun launchOnMainOrScope(block: () -> Unit) {
        scope.launch {
            val mainDispatcher = try {
                Dispatchers.Main.immediate
            } catch (_: Throwable) {
                try {
                    Dispatchers.Main
                } catch (_: Throwable) {
                    null
                }
            }
            if (mainDispatcher != null) {
                try {
                    withContext(mainDispatcher) { block() }
                    return@launch
                } catch (_: IllegalStateException) {
                    // Main dispatcher unavailable in headless JVM unit tests; invoke on scope.
                }
            }
            block()
        }
    }

    private fun connect(url: String, isAdb: Boolean, token: String? = null) {
        val request = try {
            Request.Builder().url(url).build()
        } catch (_: IllegalArgumentException) {
            _lastErrorMessage.value = "Invalid server URL: $url"
            _connectionState.value = ConnectionState.ERROR
            return
        }
        lastConnectArgs = Triple(url, isAdb, token)
        reconnectJob?.cancel()
        val gen = connectGeneration.incrementAndGet()
        sessionEstablished = false
        webSocket?.cancel()
        webSocket = null
        failPendingRpcs(RPC_ERR_DISCONNECTED, "Disconnected: reconnecting")
        _connectionState.value = ConnectionState.CONNECTING

        webSocket = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                scope.launch(incomingMessageDispatcher) {
                    if (gen != connectGeneration.get()) return@launch
                    val current = webSocket
                    if (current != null && current !== ws) return@launch
                    webSocket = ws
                    sessionEstablished = false
                    // Keep state as CONNECTING until `session.hello` succeeds!
                    _connectionState.value = ConnectionState.CONNECTING
                    AppLogger.i("SyncClient", "Socket opened to Emacs (isAdb=$isAdb), sending session.hello")

                    val params = JSONObject().apply {
                        put("clientName", Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android tablet")
                        put("version", "0.2.0")
                        put("protocolVersion", PROTOCOL_VERSION)
                        if (token != null) put("token", token)
                    }
                    val sent = sendRpc(
                        method = "session.hello",
                        params = params,
                        queueIfOffline = false,
                        allowDuringHandshake = true,
                        onRpcError = { code, errMsg ->
                            if (gen != connectGeneration.get()) return@sendRpc
                            sessionEstablished = false
                            if (code == RPC_ERR_DISCONNECTED) {
                                return@sendRpc
                            }
                            // Auth / handshake rejected by Emacs (e.g. -32001 bad/missing token):
                            // halt rapid auto-reconnect until the user provides new credentials.
                            authFailed = true
                            reconnectJob?.cancel()
                            connectGeneration.incrementAndGet()
                            if (webSocket === ws) webSocket = null
                            _lastErrorMessage.value = "Authentication failed: $errMsg"
                            _connectionState.value = ConnectionState.ERROR
                            failPendingRpcs(code, "Authentication failed: $errMsg")
                            runCatching { ws.close(1008, "Authentication failed") }
                        }
                    ) { result ->
                        if (gen != connectGeneration.get()) return@sendRpc
                        authFailed = false
                        reconnectAttempt = 0
                        sessionEstablished = true
                        _lastErrorMessage.value = null
                        _serverCapabilities.value =
                            result.optJSONArray("capabilities")
                                ?.let { OrgWireCodec.jsonArrayToStringList(it).toSet() }
                                .orEmpty()
                        val themeObj = result.optJSONObject("theme")
                        if (themeObj != null) {
                            applyRemoteEmacsTheme(themeObj, isExplicitThemeChange = false)
                        }
                        _connectionState.value =
                            if (isAdb) ConnectionState.CONNECTED_ADB else ConnectionState.CONNECTED_NETWORK

                        val activeId = result.optString("activeNodeId", "")
                        scope.launch postHello@{
                            cacheLoaded.await()
                            if (gen != connectGeneration.get() || !isConnected()) return@postHello
                            flushOfflineMutationQueueSuspend()
                            if (gen != connectGeneration.get() || !isConnected()) return@postHello
                            refreshNodeList()
                            fetchBufferOutline()
                            val nodeToFetch = activeId.takeIf { it.isNotEmpty() && it != "null" }
                                ?: _activeSnapshot.value?.nodeId?.takeIf { it.isNotEmpty() }
                            if (nodeToFetch != null) {
                                fetchNode(nodeToFetch)
                            }
                        }
                    }
                    if (!sent && gen == connectGeneration.get()) {
                        if (webSocket === ws) webSocket = null
                        _connectionState.value = if (_activeSnapshot.value != null) {
                            ConnectionState.OFFLINE_CACHED
                        } else {
                            ConnectionState.DISCONNECTED
                        }
                        scheduleReconnect()
                    }
                }
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (gen != connectGeneration.get()) return
                scope.launch(incomingMessageDispatcher) {
                    if (gen != connectGeneration.get()) return@launch
                    val current = webSocket
                    if (current != null && current !== ws) return@launch
                    runCatching { handleIncomingMessage(text) }
                        .onFailure { AppLogger.e("SyncClient", "Failed to handle message", it) }
                }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (gen != connectGeneration.get()) return
                val httpCode = response?.code
                scope.launch(incomingMessageDispatcher) {
                    if (gen != connectGeneration.get()) return@launch
                    val current = webSocket
                    if (current != null && current !== ws) return@launch
                    sessionEstablished = false
                    if (webSocket === ws) webSocket = null
                    val httpAuthRejected = httpCode == 401 || httpCode == 403
                    if (httpAuthRejected) {
                        authFailed = true
                    }
                    val errorDetail = when {
                        httpAuthRejected -> "Authentication failed: HTTP $httpCode. Check session token."
                        t is java.net.ConnectException -> "Connection refused. Is Emacs running (M-x org-writenotes-start-server)?"
                        t is java.net.SocketTimeoutException -> "Connection timed out. Check network or Tailscale status."
                        else -> t.localizedMessage ?: "Failed to connect to Emacs."
                    }
                    failPendingRpcs(RPC_ERR_DISCONNECTED, "Disconnected: $errorDetail")
                    AppLogger.e("SyncClient", "Connection failure: $errorDetail", t)
                    _lastErrorMessage.value = errorDetail
                    _connectionState.value = if (!authFailed && _activeSnapshot.value != null) {
                        ConnectionState.OFFLINE_CACHED
                    } else {
                        ConnectionState.ERROR
                    }
                    if (!authFailed) {
                        scheduleReconnect()
                    }
                }
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (gen != connectGeneration.get()) return
                scope.launch(incomingMessageDispatcher) {
                    if (gen != connectGeneration.get()) return@launch
                    val current = webSocket
                    if (current != null && current !== ws) return@launch
                    sessionEstablished = false
                    if (webSocket === ws) webSocket = null
                    failPendingRpcs(RPC_ERR_DISCONNECTED, "Disconnected: ${reason.ifEmpty { "connection closed ($code)" }}")
                    if (authFailed) {
                        _connectionState.value = ConnectionState.ERROR
                        return@launch
                    }
                    _connectionState.value = if (_activeSnapshot.value != null) {
                        ConnectionState.OFFLINE_CACHED
                    } else {
                        ConnectionState.DISCONNECTED
                    }
                    scheduleReconnect()
                }
            }
        })
    }

    fun refreshNodeList(query: String = "") {
        val params = JSONObject().apply {
            put("filter", "pushed_history")
            put("query", query)
        }
        sendRpc("node.list", params, queueIfOffline = false) { result ->
            val remoteList = OrgWireCodec.parseSummaryList(result.optJSONArray("nodes"))
            if (remoteList.isNotEmpty()) {
                val merged = (remoteList + _nodeSummaries.value)
                    .distinctBy { it.nodeId }
                    .take(50)
                _nodeSummaries.value = merged
                saveCachedSummariesToDisk(merged)
            }
        }
    }

    fun fetchBufferOutline() {
        val params = JSONObject().apply {
            put("filter", "buffer_outline")
        }
        sendRpc("node.list", params, queueIfOffline = false) { result ->
            _bufferOutline.value = OrgWireCodec.parseSummaryList(result.optJSONArray("nodes"))
        }
    }

    fun fetchAgendaNodes(query: String = "") {
        val params = JSONObject().apply {
            put("filter", "agenda")
            put("query", query)
        }
        sendRpc("node.list", params, queueIfOffline = false) { result ->
            _agendaNodes.value = OrgWireCodec.parseSummaryList(result.optJSONArray("nodes"))
        }
    }

    private val searchSeq = AtomicInteger(0)
    private val paletteSearchSeq = AtomicInteger(0)

    fun searchNodesForPalette(query: String) {
        val params = JSONObject().put("filter", "search").put("query", query)
        val seq = paletteSearchSeq.incrementAndGet()
        sendRpc("node.list", params, queueIfOffline = false) { result ->
            if (seq == paletteSearchSeq.get()) {
                _paletteSearchNodes.value = OrgWireCodec.parseSummaryList(result.optJSONArray("nodes"))
            }
        }
    }

    fun searchNodes(query: String) {
        val params = JSONObject().apply {
            put("filter", "search")
            put("query", query)
        }
        val seq = searchSeq.incrementAndGet()
        sendRpc("node.list", params, queueIfOffline = false) { result ->
            if (seq == searchSeq.get()) {
                _searchNodes.value = OrgWireCodec.parseSummaryList(result.optJSONArray("nodes"))
            }
        }
    }

    fun fetchGallery() {
        fetchSketchGallery()
    }

    fun fetchSketchGallery() {
        val params = JSONObject().apply {
            if ("ink.get" in _serverCapabilities.value) {
                put("omitBytes", true)
            }
        }
        sendRpc("sketch.listGallery", params, queueIfOffline = false) { result ->
            val items = OrgWireCodec.parseGalleryList(result.optJSONArray("sketches"))
            synchronized(sketchSvgzCacheLock) {
                for (item in items) {
                    val b64 = item.svgzBase64
                    if (!b64.isNullOrEmpty()) {
                        sketchSvgzCache[item.fileName] = b64
                    }
                }
            }
            _galleryItems.value = items
        }
    }

    /**
     * Fetches `.svgz` base64 bytes for [fileName], serving from the bounded 32-entry in-memory LRU
     * cache when available and falling back to `"ink.get"` RPC.
     */
    fun fetchSketchSvgz(nodeId: String?, fileName: String, onResult: (String?) -> Unit) {
        if (fileName.isBlank()) {
            onResult(null)
            return
        }
        val cached = synchronized(sketchSvgzCacheLock) { sketchSvgzCache[fileName] }
        if (cached != null) {
            onResult(cached)
            return
        }
        val params = JSONObject().apply {
            if (!nodeId.isNullOrEmpty()) put("nodeId", nodeId)
            put("fileName", fileName)
        }
        val sent = sendRpc(
            method = "ink.get",
            params = params,
            queueIfOffline = false,
            onError = {
                val localFallback = findLocalBlockSvgz(fileName)
                launchOnMainOrScope { onResult(localFallback) }
            }
        ) { result ->
            val b64 = result.optString("svgzBase64", "").takeIf { it.isNotEmpty() && it != "null" }
            if (b64 != null) {
                synchronized(sketchSvgzCacheLock) {
                    sketchSvgzCache[fileName] = b64
                }
            }
            launchOnMainOrScope { onResult(b64 ?: findLocalBlockSvgz(fileName)) }
        }
        if (!sent) {
            onResult(findLocalBlockSvgz(fileName))
        }
    }

    private fun findLocalBlockSvgz(fileName: String): String? =
        _activeSnapshot.value?.blocks
            ?.filterIsInstance<OrgBlock.InkCanvasBlock>()
            ?.firstOrNull { it.fileName == fileName }
            ?.svgzBase64
            ?.takeIf { it.isNotEmpty() }

    /**
     * Recognizes handwriting in [svgXmlOrBase64] via server `"ink.recognizeSvg"` when connected,
     * falling back on `Dispatchers.Default` to `HandwritingOcrEngine` when offline, unsupported, or blank.
     */
    fun recognizeSvgOcr(
        svgXmlOrBase64: String,
        isBase64: Boolean = false,
        onResult: (String) -> Unit
    ) {
        if (svgXmlOrBase64.isBlank()) {
            launchOnMainOrScope { onResult("") }
            return
        }
        val runFallback = {
            scope.launch(Dispatchers.Default) {
                val fallbackText = if (isBase64) {
                    HandwritingOcrEngine.extractTextFromSvgzBase64(svgXmlOrBase64)
                } else {
                    HandwritingOcrEngine.recognizeSvgFragment(svgXmlOrBase64)
                }
                launchOnMainOrScope { onResult(fallbackText) }
            }
        }
        if (!isConnected()) {
            runFallback()
            return
        }
        val params = JSONObject().apply {
            if (isBase64) {
                put("svgzBase64", svgXmlOrBase64)
            } else {
                put("svgXml", svgXmlOrBase64)
            }
        }
        val sent = sendRpc(
            method = "ink.recognizeSvg",
            params = params,
            queueIfOffline = false,
            onError = { runFallback() }
        ) { result ->
            val serverText = result.optString("text", "").takeIf { it != "null" }?.trim().orEmpty()
            if (serverText.isNotEmpty()) {
                launchOnMainOrScope { onResult(serverText) }
            } else {
                runFallback()
            }
        }
        if (!sent) {
            runFallback()
        }
    }

    fun createNode(
        title: String,
        todoKeyword: String? = "TODO",
        parentId: String? = null,
        mode: String = "child",
        createSketch: Boolean = false
    ) {
        val params = JSONObject().apply {
            put("title", title)
            if (todoKeyword != null) put("todoKeyword", todoKeyword)
            if (parentId != null) put("parentId", parentId)
            put("mode", mode)
            put("createSketch", createSketch)
        }
        sendRpc("node.create", params, queueIfOffline = true) { result ->
            updateActiveSnapshot(result)
            fetchBufferOutline()
        }
    }

    fun clearHistory() {
        val currentActive = _activeSnapshot.value
        val kept = if (currentActive != null) {
            listOf(OrgWireCodec.summaryFromSnapshot(currentActive))
        } else {
            emptyList()
        }
        _nodeSummaries.value = kept
        saveCachedSummariesToDisk(kept)
    }

    fun fetchNode(nodeId: String) {
        flushPendingInkCommits()
        if (!isConnected()) {
            scope.launch(Dispatchers.IO) {
                cacheLoaded.await()
                loadCachedSnapshotForNode(nodeId)?.let {
                    _activeSnapshot.value = it
                }
            }
            return
        }
        val params = JSONObject().apply { put("nodeId", nodeId) }
        sendRpc("node.get", params, queueIfOffline = false) { result ->
            updateActiveSnapshot(result)
        }
    }

    fun cycleTodoState(snapshot: OrgNodeSnapshot) {
        val all = snapshot.header.todoKeywordsAll.ifEmpty { listOf("TODO", "NEXT", "DONE") }
        val current = snapshot.header.todoKeyword
        val nextIdx = if (current == null) 0 else (all.indexOf(current) + 1) % all.size
        val nextTodo = all[nextIdx]
        updateHeader(snapshot.nodeId, todoKeyword = nextTodo)
    }

    fun cyclePriority(snapshot: OrgNodeSnapshot) {
        val current = snapshot.header.priority
        val nextPrio = when (current) {
            null -> "A"
            "A" -> "B"
            "B" -> "C"
            else -> "A"
        }
        updateHeader(snapshot.nodeId, priority = nextPrio)
    }

    fun updateHeader(
        nodeId: String,
        todoKeyword: String? = null,
        priority: String? = null,
        title: String? = null,
        tags: List<String>? = null,
        scheduled: String? = null,
        deadline: String? = null
    ) {
        mutateActiveSnapshotOptimistically(nodeId, updateSummaries = true) { cur ->
            val hdr = cur.header
            cur.copy(
                header = hdr.copy(
                    todoKeyword = if (todoKeyword != null) todoKeyword.ifEmpty { null } else hdr.todoKeyword,
                    priority = if (priority != null) priority.ifEmpty { null } else hdr.priority,
                    title = title ?: hdr.title,
                    tags = tags ?: hdr.tags,
                    scheduled = if (scheduled != null) scheduled.ifEmpty { null } else hdr.scheduled,
                    deadline = if (deadline != null) deadline.ifEmpty { null } else hdr.deadline
                )
            )
        }
        val params = JSONObject().apply {
            put("nodeId", nodeId)
            if (todoKeyword != null) put("todoKeyword", todoKeyword)
            if (priority != null) put("priority", priority)
            if (title != null) put("title", title)
            if (tags != null) put("tags", JSONArray(tags))
            if (scheduled != null) put("scheduled", scheduled)
            if (deadline != null) put("deadline", deadline)
        }
        sendRpc("node.updateHeader", params, queueIfOffline = true) { result ->
            updateActiveSnapshot(result)
        }
    }

    fun toggleCheckbox(nodeId: String, line: Int, checked: Boolean) {
        setCheckboxState(nodeId, line, if (checked) ChecklistState.CHECKED else ChecklistState.UNCHECKED)
    }

    fun setCheckboxState(nodeId: String, line: Int, state: ChecklistState) {
        mutateActiveSnapshotOptimistically(nodeId) { cur ->
            cur.copy(blocks = cur.blocks.map { blk ->
                if (blk is OrgBlock.ChecklistBlock) {
                    blk.copy(items = blk.items.map { item ->
                        if (item.line == line) item.copy(state = state) else item
                    })
                } else {
                    blk
                }
            })
        }
        val params = JSONObject().apply {
            put("nodeId", nodeId)
            put("line", line)
            put("state", state.toWire())
        }
        sendRpc("node.toggleCheckbox", params, queueIfOffline = true) { result ->
            updateActiveSnapshot(result)
        }
    }

    fun updateChecklistItem(
        nodeId: String,
        line: Int,
        text: String? = null,
        state: ChecklistState? = null,
        action: String? = null
    ) {
        if (action == null && (text != null || state != null)) {
            mutateActiveSnapshotOptimistically(nodeId) { cur ->
                cur.copy(blocks = cur.blocks.map { blk ->
                    if (blk is OrgBlock.ChecklistBlock) {
                        blk.copy(items = blk.items.map { item ->
                            if (item.line == line) {
                                item.copy(
                                    text = text ?: item.text,
                                    state = state ?: item.state
                                )
                            } else {
                                item
                            }
                        })
                    } else {
                        blk
                    }
                })
            }
        }
        val params = JSONObject().apply {
            put("nodeId", nodeId)
            put("line", line)
            if (text != null) put("text", text)
            if (state != null) put("state", state.toWire())
            if (action != null) put("action", action)
        }
        sendRpc("node.updateChecklistItem", params, queueIfOffline = true) { result ->
            updateActiveSnapshot(result)
        }
    }

    fun deleteChecklistItem(nodeId: String, line: Int) {
        mutateActiveSnapshotOptimistically(nodeId) { cur ->
            cur.copy(
                blocks = cur.blocks.mapNotNull { blk ->
                    if (blk is OrgBlock.ChecklistBlock) {
                        val remaining = blk.items.filterNot { it.line == line }
                            .mapIndexed { idx, it -> it.copy(index = idx) }
                        if (remaining.isEmpty()) null else blk.copy(items = remaining)
                    } else {
                        blk
                    }
                }
            )
        }
        val params = JSONObject().apply {
            put("nodeId", nodeId)
            put("line", line)
        }
        sendRpc("node.deleteChecklistItem", params, queueIfOffline = true) { result ->
            updateActiveSnapshot(result)
        }
    }

    fun executeCodeBlock(nodeId: String, startLine: Int) {
        val params = JSONObject().apply {
            put("nodeId", nodeId)
            put("startLine", startLine)
        }
        sendRpc("node.executeCodeBlock", params, queueIfOffline = false) { result ->
            updateActiveSnapshot(result)
        }
    }

    fun updateTableCell(nodeId: String, startLine: Int, row: Int, col: Int, value: String) {
        mutateActiveSnapshotOptimistically(nodeId) { cur ->
            cur.copy(blocks = cur.blocks.map { blk ->
                if (blk is OrgBlock.TableBlock && blk.startLine == startLine) {
                    blk.copy(rows = blk.rows.mapIndexed { rIdx, r ->
                        if (rIdx == row) {
                            r.mapIndexed { cIdx, c -> if (cIdx == col) value else c }
                        } else {
                            r
                        }
                    })
                } else {
                    blk
                }
            })
        }
        val params = JSONObject().apply {
            put("nodeId", nodeId)
            put("startLine", startLine)
            put("row", row)
            put("col", col)
            put("value", value)
        }
        sendRpc("node.updateTableCell", params, queueIfOffline = true) { result ->
            updateActiveSnapshot(result)
        }
    }

    fun clockIn(nodeId: String, effort: String? = null) {
        val params = JSONObject().apply {
            put("nodeId", nodeId)
            if (!effort.isNullOrBlank()) put("effort", effort.trim())
        }
        sendRpc("node.clockIn", params, queueIfOffline = false) { result ->
            updateActiveSnapshot(result)
        }
    }

    fun clockOut(nodeId: String) {
        val params = JSONObject().apply { put("nodeId", nodeId) }
        sendRpc("node.clockOut", params, queueIfOffline = false) { result ->
            updateActiveSnapshot(result)
        }
    }

    fun insertOcrText(
        nodeId: String,
        text: String,
        mode: String = "paragraph",
        fileName: String? = null
    ) {
        val params = JSONObject().apply {
            put("nodeId", nodeId)
            put("text", text)
            put("mode", mode)
            if (!fileName.isNullOrEmpty()) put("fileName", fileName)
        }
        sendRpc("node.insertOcrText", params, queueIfOffline = true) { result ->
            updateActiveSnapshot(result)
        }
    }

    fun sendLaserPoint(nodeId: String, fileName: String, x: Float, y: Float) {
        val params = JSONObject().apply {
            put("nodeId", nodeId)
            put("fileName", fileName)
            put("x", x.toDouble())
            put("y", y.toDouble())
        }
        sendRpc("ink.laser", params, queueIfOffline = false)
    }

    private fun insertBlockAfterLine(blocks: List<OrgBlock>, afterLine: Int?, newBlock: OrgBlock): List<OrgBlock> {
        if (blocks.isEmpty()) return listOf(newBlock)
        if (afterLine == null) return blocks + newBlock
        if (afterLine < blocks.first().startLine) return listOf(newBlock) + blocks
        val matchIdx = blocks.indexOfLast { afterLine in it.startLine..it.endLine }
            .takeIf { it >= 0 }
            ?: blocks.indexOfLast { it.endLine <= afterLine }
        if (matchIdx < 0) return blocks + newBlock
        val out = ArrayList<OrgBlock>(blocks.size + 1)
        out.addAll(blocks.subList(0, matchIdx + 1))
        out.add(newBlock)
        out.addAll(blocks.subList(matchIdx + 1, blocks.size))
        return out
    }

    fun insertParagraphBlock(
        nodeId: String,
        afterLine: Int? = null,
        text: String = "New paragraph"
    ) {
        mutateActiveSnapshotOptimistically(nodeId) { cur ->
            val startLn = (afterLine ?: cur.blocks.lastOrNull()?.endLine ?: 1) + 1
            val endLn = startLn + (text.lines().size - 1).coerceAtLeast(0)
            val newBlock = OrgBlock.ParagraphBlock(
                blockId = "para-local-${System.nanoTime()}",
                startLine = startLn,
                endLine = endLn,
                text = text
            )
            cur.copy(blocks = insertBlockAfterLine(cur.blocks, afterLine, newBlock))
        }
        val params = JSONObject().apply {
            put("nodeId", nodeId)
            if (afterLine != null) put("afterLine", afterLine)
            put("text", text)
        }
        sendRpc("node.insertParagraph", params, queueIfOffline = true) { result ->
            updateActiveSnapshot(result)
        }
    }

    fun insertChecklistBlock(
        nodeId: String,
        afterLine: Int? = null,
        firstItemText: String = "New item"
    ) {
        mutateActiveSnapshotOptimistically(nodeId) { cur ->
            val startLn = (afterLine ?: cur.blocks.lastOrNull()?.endLine ?: 1) + 1
            val newBlock = OrgBlock.ChecklistBlock(
                blockId = "chk-local-${System.nanoTime()}",
                startLine = startLn,
                endLine = startLn,
                items = listOf(
                    ChecklistItem(
                        index = 0,
                        line = startLn,
                        state = ChecklistState.UNCHECKED,
                        text = firstItemText
                    )
                )
            )
            cur.copy(blocks = insertBlockAfterLine(cur.blocks, afterLine, newBlock))
        }
        val params = JSONObject().apply {
            put("nodeId", nodeId)
            if (afterLine != null) put("afterLine", afterLine)
            put("text", firstItemText)
        }
        sendRpc("node.insertChecklist", params, queueIfOffline = true) { result ->
            updateActiveSnapshot(result)
        }
    }

    fun addChecklistItem(nodeId: String, text: String, afterLine: Int? = null) {
        mutateActiveSnapshotOptimistically(nodeId) { cur ->
            val targetIdx = if (afterLine != null) {
                cur.blocks.indexOfFirst { blk ->
                    blk is OrgBlock.ChecklistBlock && afterLine in blk.startLine..blk.endLine
                }
            } else {
                cur.blocks.indexOfLast { it is OrgBlock.ChecklistBlock }
            }
            if (targetIdx >= 0) {
                val target = cur.blocks[targetIdx] as OrgBlock.ChecklistBlock
                val newLine = (afterLine ?: target.items.lastOrNull()?.line ?: target.endLine) + 1
                val newItem = ChecklistItem(
                    index = target.items.size,
                    line = newLine,
                    state = ChecklistState.UNCHECKED,
                    text = text
                )
                val updatedBlk = target.copy(
                    endLine = maxOf(target.endLine, newLine),
                    items = target.items + newItem
                )
                cur.copy(blocks = cur.blocks.mapIndexed { i, b -> if (i == targetIdx) updatedBlk else b })
            } else {
                val startLn = (afterLine ?: cur.blocks.lastOrNull()?.endLine ?: 1) + 1
                val newBlk = OrgBlock.ChecklistBlock(
                    blockId = "chk-local-${System.nanoTime()}",
                    startLine = startLn,
                    endLine = startLn,
                    items = listOf(ChecklistItem(0, startLn, ChecklistState.UNCHECKED, text))
                )
                cur.copy(blocks = insertBlockAfterLine(cur.blocks, afterLine, newBlk))
            }
        }
        val params = JSONObject().apply {
            put("nodeId", nodeId)
            put("text", text)
            if (afterLine != null) put("afterLine", afterLine)
        }
        sendRpc("node.addChecklistItem", params, queueIfOffline = true) { result ->
            updateActiveSnapshot(result)
        }
    }

    fun updateParagraph(
        nodeId: String,
        startLine: Int,
        endLine: Int,
        oldText: String,
        newText: String
    ) {
        mutateActiveSnapshotOptimistically(nodeId) { cur ->
            cur.copy(blocks = cur.blocks.map { blk ->
                if (blk is OrgBlock.ParagraphBlock && (blk.startLine == startLine || blk.text == oldText)) {
                    blk.copy(
                        endLine = blk.startLine + (newText.lines().size - 1).coerceAtLeast(0),
                        text = newText
                    )
                } else {
                    blk
                }
            })
        }
        val params = JSONObject().apply {
            put("nodeId", nodeId)
            put("startLine", startLine)
            put("endLine", endLine)
            put("oldText", oldText)
            put("text", newText)
        }
        sendRpc("node.updateParagraph", params, queueIfOffline = true) { result ->
            updateActiveSnapshot(result)
        }
    }

    fun setProperty(nodeId: String, key: String, value: String) {
        mutateActiveSnapshotOptimistically(nodeId) { cur ->
            val updatedProps = LinkedHashMap(cur.header.properties)
            if (value.isEmpty()) {
                updatedProps.remove(key)
            } else {
                updatedProps[key] = value
            }
            cur.copy(header = cur.header.copy(properties = updatedProps))
        }
        val params = JSONObject().apply {
            put("nodeId", nodeId)
            put("key", key)
            put("value", value)
        }
        sendRpc("node.setProperty", params, queueIfOffline = true) { result ->
            updateActiveSnapshot(result)
        }
    }

    /** E4: Flag node for spaced repetition (org-drill / Anki). */
    fun flagAsFlashcard(nodeId: String, onComplete: (() -> Unit)? = null) {
        val params = JSONObject().apply { put("nodeId", nodeId) }
        sendRpc("node.flagFlashcard", params, queueIfOffline = true) {
            onComplete?.invoke()
        }
    }

    private fun buildBlankSvgzBase64(width: Int, height: Int, xRuling: Int = 40, yRuling: Int = 40): String {
        val xml = """<?xml version="1.0" encoding="UTF-8" standalone="no"?>
<svg xmlns="http://www.w3.org/2000/svg" width="$width" height="$height" viewBox="0 0 $width $height">
<svg class="write-doc" width="$width" height="$height" viewBox="0 0 $width $height">
<g class="write-page" width="$width" height="$height" xruling="$xRuling" yruling="$yRuling" marginLeft="0" color="#FFFFFFFF">
<rect class="write-background" x="0" y="0" width="$width" height="$height" fill="#FFFFFF"/>
</g>
<g class="write-content">
</g>
</svg>
</svg>"""
        return runCatching { SvgLayers.gzipToBase64(xml) }.getOrDefault("")
    }

    fun insertInkBlock(
        nodeId: String,
        afterLine: Int? = null,
        width: Int = 1200,
        height: Int = 600
    ) {
        var offlineFileName: String? = null
        if (!isConnected()) {
            val current = _activeSnapshot.value
            if (current != null && current.nodeId == nodeId) {
                val slug = current.header.title.lowercase(Locale.US)
                    .replace(Regex("[^a-z0-9]+"), "-")
                    .trim('-')
                    .ifEmpty { "sketch" }
                val ts = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                val localFileName = "$slug-$ts.svgz"
                offlineFileName = localFileName
                val blankB64 = buildBlankSvgzBase64(width, height)
                if (blankB64.isNotEmpty()) {
                    synchronized(sketchSvgzCacheLock) {
                        sketchSvgzCache[localFileName] = blankB64
                    }
                }
                val ln = afterLine ?: (current.blocks.lastOrNull()?.endLine ?: 1)
                val newBlock = OrgBlock.InkCanvasBlock(
                    blockId = "ink-offline-$ts",
                    startLine = ln,
                    endLine = ln,
                    fileName = localFileName,
                    linkText = "[[file:images/$localFileName]]",
                    width = width,
                    height = height,
                    xRuling = 40,
                    yRuling = 40,
                    svgzBase64 = blankB64
                )
                mutateActiveSnapshotOptimistically(nodeId, updateSummaries = true) { cur ->
                    cur.copy(blocks = insertBlockAfterLine(cur.blocks, afterLine, newBlock))
                }
            }
        }
        val params = JSONObject().apply {
            put("nodeId", nodeId)
            if (afterLine != null) put("afterLine", afterLine)
            put("width", width)
            put("height", height)
            if (offlineFileName != null) put("fileName", offlineFileName)
        }
        sendRpc("node.insertInkBlock", params, queueIfOffline = true) { result ->
            updateActiveSnapshot(result)
        }
    }

    fun deleteInkBlock(
        nodeId: String,
        fileName: String,
        linkText: String = "",
        deleteFileOnDisk: Boolean = true
    ) {
        mutateActiveSnapshotOptimistically(nodeId, updateSummaries = true) { cur ->
            cur.copy(blocks = cur.blocks.filterNot {
                it is OrgBlock.InkCanvasBlock && it.fileName == fileName
            })
        }

        // Cancel pending debounce commits for this file and release retained native session
        commitDebounceJobs.remove(fileName)?.cancel()
        pendingInkCommits.remove(fileName)?.let { abandoned ->
            runCatching { abandoned.exportSvgzBase64Provider(false) }
        }
        inFlightRecoverySeq.remove(fileName)
        inFlightInkCommits.remove(fileName)
        synchronized(sketchSvgzCacheLock) {
            sketchSvgzCache.remove(fileName)
        }
        if (knownEtags.remove(fileName) != null) {
            persistKnownEtagsToDisk()
        }
        clearRecovery(fileName)

        if (deleteFileOnDisk) {
            appContext?.let { ctx ->
                scope.launch(Dispatchers.IO) {
                    runCatching { AudioSketchRecorder.deleteAllForSketch(ctx, fileName) }
                }
            }
        }

        // Cancel and purge any pending offline ink commits or creations for this file
        synchronized(queueLock) {
            offlineMutationQueue.removeAll {
                (it.method == "ink.commit" || it.method == "node.insertInkBlock") && it.fileName == fileName
            }
            _pendingOfflineCount.value = offlineMutationQueue.size
        }
        persistOfflineQueueToDisk()

        val params = JSONObject().apply {
            put("nodeId", nodeId)
            put("fileName", fileName)
            if (linkText.isNotEmpty()) put("linkText", linkText)
            put("deleteFile", deleteFileOnDisk)
        }
        sendRpc("node.deleteInkBlock", params, queueIfOffline = true) { result ->
            updateActiveSnapshot(result)
        }
    }

    fun insertInkBlockAtParagraphSplit(
        nodeId: String,
        startLine: Int,
        endLine: Int,
        textBefore: String,
        textAfter: String,
        width: Int = 1200,
        height: Int = 600
    ) {
        val params = JSONObject().apply {
            put("nodeId", nodeId)
            put("splitStartLine", startLine)
            put("splitEndLine", endLine)
            put("textBefore", textBefore)
            put("textAfter", textAfter)
            put("width", width)
            put("height", height)
        }
        sendRpc("node.insertInkBlock", params, queueIfOffline = true) { result ->
            updateActiveSnapshot(result)
        }
    }

    /**
     * Streams a single stroke `<path .../>` immediately on stylus pen-up, then
     * schedules a debounced `.svgz` full binary commit on a background IO thread
     * so `.svgz` gzip compression + Base64 encoding never block the UI thread.
     */
    fun streamStrokeAndScheduleCommit(
        nodeId: String,
        fileName: String,
        pathXml: String,
        canvasWidth: Int,
        canvasHeight: Int,
        exportSvgzBase64Provider: (Boolean) -> String
    ) {
        _activeSnapshot.update { cur ->
            val targetBlock = if (cur != null && cur.nodeId == nodeId) {
                cur.blocks.firstOrNull {
                    it is OrgBlock.InkCanvasBlock && it.fileName == fileName
                } as? OrgBlock.InkCanvasBlock
            } else {
                null
            }
            if (cur != null && targetBlock != null &&
                (targetBlock.width != canvasWidth || targetBlock.height != canvasHeight)
            ) {
                cur.copy(blocks = cur.blocks.map { blk ->
                    if (blk is OrgBlock.InkCanvasBlock && blk.fileName == fileName) {
                        blk.copy(width = canvasWidth, height = canvasHeight)
                    } else {
                        blk
                    }
                })
            } else {
                cur
            }
        }

        val deltaParams = JSONObject().apply {
            put("nodeId", nodeId)
            put("fileName", fileName)
            put("op", "stroke_add")
            put("pathXml", pathXml)
            put("canvasWidth", canvasWidth)
            put("canvasHeight", canvasHeight)
        }
        sendRpc("ink.delta", deltaParams, queueIfOffline = false)

        val pending = PendingInkCommit(
            nodeId = nodeId,
            fileName = fileName,
            canvasWidth = canvasWidth,
            canvasHeight = canvasHeight,
            exportSvgzBase64Provider = exportSvgzBase64Provider
        )
        pendingInkCommits.put(fileName, pending)?.let { superseded ->
            if (superseded !== pending) {
                runCatching { superseded.exportSvgzBase64Provider(false) }
            }
        }

        commitDebounceJobs.remove(fileName)?.cancel()
        commitDebounceJobs[fileName] = scope.launch(Dispatchers.IO) {
            delay(INK_COMMIT_DEBOUNCE_MS)
            val toCommit = pendingInkCommits.remove(fileName) ?: return@launch
            executeInkCommit(toCommit)
        }
    }

    /** Immediately commit every sketch with a pending debounced save (call from onPause/onTrimMemory). */
    fun flushAllPendingCommits() {
        flushPendingInkCommits()
    }

    /**
     * Asynchronously exports and commits any pending debounced `.svgz` ink changes
     * on `Dispatchers.IO` so `.svgz` gzip compression and Base64 encoding never block the UI thread.
     */
    fun flushPendingInkCommits() {
        val keys = pendingInkCommits.keys.toList()
        for (fileName in keys) {
            commitDebounceJobs.remove(fileName)?.cancel()
            val pending = pendingInkCommits.remove(fileName) ?: continue
            scope.launch(Dispatchers.IO) {
                executeInkCommit(pending)
            }
        }
    }

    private fun executeInkCommit(pending: PendingInkCommit) {
        val svgzBase64 = runCatching { pending.exportSvgzBase64Provider(true) }.getOrDefault("")
        if (svgzBase64.isNotEmpty()) {
            updateLocalBlockSvgz(
                pending.nodeId,
                pending.fileName,
                pending.canvasWidth,
                pending.canvasHeight,
                svgzBase64
            )
            commitSvgz(pending.nodeId, pending.fileName, pending.canvasWidth, pending.canvasHeight, svgzBase64)
        }
    }

    /** Sends a full `.svgz` commit. Handwriting recognition happens later on the Emacs side, once the sketch has been idle. */
    private fun commitSvgz(nodeId: String, fileName: String, canvasWidth: Int, canvasHeight: Int, svgzBase64: String) {
        val commitParams = JSONObject().apply {
            put("nodeId", nodeId)
            put("fileName", fileName)
            put("width", canvasWidth)
            put("height", canvasHeight)
            put("svgzBase64", svgzBase64)
        }
        sendInkCommit(commitParams)
    }

    private fun updateLocalBlockSvgz(
        nodeId: String,
        fileName: String,
        canvasWidth: Int,
        canvasHeight: Int,
        svgzBase64: String
    ) {
        synchronized(sketchSvgzCacheLock) {
            sketchSvgzCache[fileName] = svgzBase64
        }
        mutateActiveSnapshotOptimistically(nodeId) { cur ->
            cur.copy(blocks = cur.blocks.map { blk ->
                if (blk is OrgBlock.InkCanvasBlock && blk.fileName == fileName) {
                    blk.copy(
                        width = canvasWidth,
                        height = canvasHeight,
                        svgzBase64 = svgzBase64
                    )
                } else {
                    blk
                }
            })
        }
    }

    fun flushPendingInkCommit(
        nodeId: String,
        fileName: String,
        canvasWidth: Int,
        canvasHeight: Int,
        svgzBase64: String
    ) {
        commitDebounceJobs.remove(fileName)?.cancel()
        pendingInkCommits.remove(fileName)?.let { abandoned ->
            runCatching { abandoned.exportSvgzBase64Provider(false) }
        }
        if (svgzBase64.isEmpty()) return
        updateLocalBlockSvgz(nodeId, fileName, canvasWidth, canvasHeight, svgzBase64)
        scope.launch(Dispatchers.IO) { commitSvgz(nodeId, fileName, canvasWidth, canvasHeight, svgzBase64) }
    }

    // --- A3 / A7: etag tracking & conflict surfacing -------------------------
    private val _conflictedFiles = MutableStateFlow<Set<String>>(emptySet())
    /** Files whose last commit conflicted; Emacs saved our copy as `*.conflict-*.svgz`. */
    val conflictedFiles: StateFlow<Set<String>> = _conflictedFiles

    private val _serverCapabilities = MutableStateFlow<Set<String>>(emptySet())
    val serverCapabilities: StateFlow<Set<String>> = _serverCapabilities

    // --- E5: multi-client presence (broadcast by Emacs as `presence.update`) ---
    data class PresenceClient(val id: String, val name: String, val nodeId: String?)

    private val _presence = MutableStateFlow<List<PresenceClient>>(emptyList())
    /** Every client currently connected to the Emacs server, including this one. */
    val presence: StateFlow<List<PresenceClient>> = _presence

    // --- D4: large-sketch warning (based on committed size; strokes dominate the payload) ---
    private val _largeSketches = MutableStateFlow<Set<String>>(emptySet())
    /** Sketches whose committed `.svgz` exceeds [LARGE_SKETCH_BASE64_CHARS]; the UI warns about these. */
    val largeSketches: StateFlow<Set<String>> = _largeSketches

    private fun trackSketchSize(file: String, base64Length: Int) {
        _largeSketches.update { if (base64Length > LARGE_SKETCH_BASE64_CHARS) it + file else it - file }
    }

    /** Node each conflicted sketch belongs to, so the resolution RPC can locate its file. */
    private val conflictNodeIds = ConcurrentHashMap<String, String>()

    private fun markInkInFlight(fileName: String, seq: Long) {
        if (fileName.isEmpty()) return
        inFlightInkCommits.computeIfAbsent(fileName) { ConcurrentHashMap.newKeySet() }.add(seq)
    }

    private fun unmarkInkInFlight(fileName: String, seq: Long) {
        if (fileName.isEmpty()) return
        inFlightInkCommits.computeIfPresent(fileName) { _, set ->
            set.remove(seq)
            if (set.isEmpty()) null else set
        }
    }

    /**
     * True if [fileName] has uncommitted debounced strokes, an in-flight `ink.commit` RPC awaiting
     * Emacs's response, or a queued offline `ink.commit` awaiting replay.
     */
    private fun hasLocalPendingInk(fileName: String): Boolean {
        if (fileName.isEmpty()) return false
        if (pendingInkCommits.containsKey(fileName)) return true
        if (inFlightInkCommits[fileName]?.isNotEmpty() == true) return true
        synchronized(queueLock) {
            if (offlineMutationQueue.any { it.method == "ink.commit" && it.fileName == fileName }) {
                return true
            }
        }
        return false
    }

    private fun sendInkCommit(params: JSONObject) {
        val file = params.optString("fileName")
        params.optString("nodeId").takeIf { it.isNotEmpty() }?.let { conflictNodeIds[file] = it }
        val b64 = params.optString("svgzBase64")
        trackSketchSize(file, b64.length)
        if (b64.isNotEmpty()) {
            synchronized(sketchSvgzCacheLock) {
                sketchSvgzCache[file] = b64
            }
        }
        if (!params.has("baseEtag") || params.optString("baseEtag").isEmpty()) {
            val etag = synchronized(queueLock) {
                offlineMutationQueue.firstOrNull {
                    it.method == "ink.commit" && it.fileName == file && it.baseEtag.isNotEmpty()
                }?.baseEtag
            } ?: knownEtags[file]
            if (!etag.isNullOrEmpty()) {
                params.put("baseEtag", etag)
            }
        }
        val paramsJson = params.toString()
        val commitSeq = recoveryCommitSeq.incrementAndGet()
        inFlightRecoverySeq[file] = commitSeq
        markInkInFlight(file, commitSeq)
        writeRecovery(file, paramsJson)
        val sent = sendRpc(
            method = "ink.commit",
            params = params,
            queueIfOffline = true,
            preSerializedParams = paramsJson,
            onRpcError = { _, _ ->
                unmarkInkInFlight(file, commitSeq)
            }
        ) { result ->
            unmarkInkInFlight(file, commitSeq)
            onInkCommitResult(file, result, commitSeq)
        }
        if (!sent) {
            unmarkInkInFlight(file, commitSeq)
        }
    }

    private fun onInkCommitResult(file: String, result: JSONObject, commitSeq: Long? = null) {
        val shouldClear = if (commitSeq != null) {
            inFlightRecoverySeq.remove(file, commitSeq)
        } else {
            inFlightRecoverySeq.remove(file)
            true
        }
        if (shouldClear && inFlightInkCommits[file]?.isNotEmpty() != true) {
            clearRecovery(file)
        }
        val etag = result.optString("etag", "").takeIf { it != "null" }.orEmpty()
        if (result.optBoolean("conflict", false)) {
            _conflictedFiles.update { it + file }
        } else {
            _conflictedFiles.update { it - file }
        }
        if (etag.isNotEmpty()) {
            knownEtags[file] = etag
            persistKnownEtagsToDisk()
        }
    }

    // --- D2: crash-recovery snapshots (one file per sketch, deleted once Emacs acks the commit) ---
    private val recoveryDir: File? get() = cacheDir?.let { File(it, "recovery").apply { mkdirs() } }

    private fun recoveryFile(fileName: String): File? =
        recoveryDir?.let {
            val digest = MessageDigest.getInstance("SHA-256").digest(fileName.toByteArray(Charsets.UTF_8))
            File(it, "${digest.take(12).joinToString("") { b -> "%02x".format(b) }}.json")
        }

    private fun writeRecovery(fileName: String, paramsJson: String) {
        synchronized(recoveryFileLock) {
            val f = recoveryFile(fileName) ?: return
            runCatching {
                val tmp = File(f.parentFile, f.name + ".tmp")
                tmp.writeText(paramsJson, Charsets.UTF_8)
                if (!tmp.renameTo(f)) {
                    f.writeText(paramsJson, Charsets.UTF_8)
                    tmp.delete()
                }
            }
        }
    }

    private fun clearRecovery(fileName: String) {
        recoveryJobs.remove(fileName)?.cancel()
        scope.launch(Dispatchers.IO) {
            synchronized(recoveryFileLock) {
                if (inFlightRecoverySeq.containsKey(fileName)) return@synchronized
                if (synchronized(queueLock) { offlineMutationQueue.any { it.method == "ink.commit" && it.fileName == fileName } }) {
                    return@synchronized
                }
                runCatching { recoveryFile(fileName)?.delete() }
            }
        }
    }

    /** Re-queues snapshots left behind by a crash; persists to SQLite before deleting recovery files. */
    private fun restoreRecoverySnapshots() {
        val dir = recoveryDir ?: return
        val files = dir.listFiles { f -> f.name.endsWith(".json") } ?: return
        if (files.isEmpty()) return
        val recoveredFiles = mutableListOf<File>()
        val corruptFiles = mutableListOf<File>()
        for (f in files) {
            val res = runCatching {
                val text = f.readText(Charsets.UTF_8)
                val params = JSONObject(text)
                synchronized(queueLock) {
                    enqueueEntryLocked("ink.commit", params, text)
                }
                AppLogger.i("SyncClient", "Recovered unsaved sketch ${params.optString("fileName")} after restart")
            }
            if (res.isSuccess) {
                recoveredFiles.add(f)
            } else {
                corruptFiles.add(f)
            }
        }
        if (recoveredFiles.isNotEmpty()) {
            _pendingOfflineCount.value = synchronized(queueLock) { offlineMutationQueue.size }
            if (persistOfflineQueueToDiskSync()) {
                recoveredFiles.forEach { runCatching { it.delete() } }
            }
        }
        corruptFiles.forEach { runCatching { it.delete() } }
    }

    fun clearConflict(fileName: String) {
        _conflictedFiles.update { it - fileName }
    }

    /** Both versions of a conflicted sketch: what Emacs has on disk and the tablet's conflict copy. */
    data class SketchConflict(
        val fileName: String,
        val nodeId: String,
        val conflictFile: String,
        val conflictCount: Int,
        val emacsSvgzBase64: String,
        val tabletSvgzBase64: String
    )

    private val _sketchReloads = MutableSharedFlow<Pair<String, String>>(extraBufferCapacity = 4)
    /** (fileName, svgzBase64) to load into open canvases after Emacs replaced the sketch (conflict resolution). */
    val sketchReloads: SharedFlow<Pair<String, String>> = _sketchReloads

    fun conflictNodeId(fileName: String): String? =
        conflictNodeIds[fileName] ?: _activeSnapshot.value?.takeIf { snap ->
            snap.blocks.any { it is OrgBlock.InkCanvasBlock && it.fileName == fileName }
        }?.nodeId

    fun fetchConflictInfo(fileName: String, onResult: (SketchConflict?, String?) -> Unit) {
        val nodeId = conflictNodeId(fileName)
        val params = JSONObject().put("fileName", fileName).apply { nodeId?.let { put("nodeId", it) } }
        val sent = sendRpc("ink.conflictInfo", params, onError = { msg -> onResult(null, msg) }) { r ->
            onResult(
                SketchConflict(
                    fileName = fileName,
                    nodeId = nodeId.orEmpty(),
                    conflictFile = r.optString("conflictFile"),
                    conflictCount = r.optInt("conflictCount", 1),
                    emacsSvgzBase64 = r.optString("emacsSvgzBase64"),
                    tabletSvgzBase64 = r.optString("tabletSvgzBase64")
                ),
                null
            )
        }
        if (!sent) onResult(null, "Not connected to Emacs")
    }

    /**
     * Resolves a sketch conflict on the Emacs side. [choice] is "emacs", "tablet" or "merged"
     * (then [mergedSvgzBase64] is written). Pending local commits of the stale content are dropped
     * first so they can't overwrite the resolution; the node is re-fetched so canvases reload.
     */
    fun resolveConflict(
        conflict: SketchConflict,
        choice: String,
        mergedSvgzBase64: String? = null,
        onDone: (String?) -> Unit
    ) {
        val file = conflict.fileName
        commitDebounceJobs.remove(file)?.cancel()
        pendingInkCommits.remove(file)?.let { abandoned -> runCatching { abandoned.exportSvgzBase64Provider(false) } }
        inFlightRecoverySeq.remove(file)
        inFlightInkCommits.remove(file)
        synchronized(queueLock) {
            offlineMutationQueue.removeAll { it.method == "ink.commit" && it.fileName == file }
            _pendingOfflineCount.value = offlineMutationQueue.size
        }
        persistOfflineQueueToDisk()
        clearRecovery(file)

        val params = JSONObject()
            .put("fileName", file)
            .put("conflictFile", conflict.conflictFile)
            .put("choice", choice)
        if (conflict.nodeId.isNotEmpty()) params.put("nodeId", conflict.nodeId)
        if (mergedSvgzBase64 != null) params.put("svgzBase64", mergedSvgzBase64)
        val sent = sendRpc("ink.resolveConflict", params, onError = { msg -> onDone(msg) }) { r ->
            r.optString("etag").takeIf { it.isNotEmpty() && it != "null" }?.let {
                knownEtags[file] = it
                persistKnownEtagsToDisk()
            }
            r.optString("svgzBase64").takeIf { it.isNotEmpty() && it != "null" }?.let { b64 ->
                synchronized(sketchSvgzCacheLock) {
                    sketchSvgzCache[file] = b64
                }
                _sketchReloads.tryEmit(file to b64)
            }
            if (r.optInt("remainingConflicts", 0) == 0) {
                _conflictedFiles.update { it - file }
                conflictNodeIds.remove(file)
            }
            if (conflict.nodeId.isNotEmpty()) fetchNode(conflict.nodeId)
            onDone(null)
        }
        if (!sent) onDone("Not connected to Emacs")
    }

    /** A2: list historical snapshots of a sketch. */
    fun fetchSketchHistory(nodeId: String, fileName: String, onResult: (List<String>) -> Unit) {
        val p = JSONObject().put("nodeId", nodeId).put("fileName", fileName)
        sendRpc("ink.history", p) { r ->
            onResult(r.optJSONArray("snapshots")?.let(OrgWireCodec::jsonArrayToStringList).orEmpty())
        }
    }

    /** A2: restore a snapshot; returns new base64 svgz to reload in the canvas. */
    fun revertSketch(nodeId: String, fileName: String, snapshot: String, onResult: (String) -> Unit) {
        val p = JSONObject().put("nodeId", nodeId).put("fileName", fileName).put("snapshot", snapshot)
        sendRpc("ink.revert", p) { r ->
            r.optString("etag").takeIf { it.isNotEmpty() && it != "null" }?.let {
                knownEtags[fileName] = it
                persistKnownEtagsToDisk()
            }
            val b64 = r.optString("svgzBase64")
            if (b64.isNotEmpty() && b64 != "null") {
                synchronized(sketchSvgzCacheLock) {
                    sketchSvgzCache[fileName] = b64
                }
            }
            onResult(b64)
        }
    }

    fun isConnected(): Boolean {
        val st = _connectionState.value
        return (st == ConnectionState.CONNECTED_ADB || st == ConnectionState.CONNECTED_NETWORK) && sessionEstablished
    }

    private fun isConnectedOrConnecting(): Boolean {
        val st = _connectionState.value
        return ((st == ConnectionState.CONNECTED_ADB || st == ConnectionState.CONNECTED_NETWORK) && sessionEstablished) ||
            st == ConnectionState.CONNECTING
    }

    /** Must be called while holding [queueLock]. Preserves original `baseEtag` across coalesced `ink.commit`s. */
    private fun enqueueEntryLocked(
        method: String,
        params: JSONObject,
        preSerializedParams: String? = null
    ) {
        val targetNodeId = params.optString("nodeId", "").takeIf { it != "null" }.orEmpty()
        val targetFileName = params.optString("fileName", "").takeIf { it != "null" }.orEmpty()
        val targetKey = params.optString("key", "").takeIf { it != "null" }.orEmpty()

        when (method) {
            "ink.commit" -> {
                if (targetFileName.isNotEmpty()) {
                    var preservedBaseEtag: String? = null
                    offlineMutationQueue.removeAll { existing ->
                        val sameSketch = existing.method == "ink.commit" &&
                            existing.fileName == targetFileName &&
                            (existing.nodeId == targetNodeId || existing.nodeId.isEmpty() || targetNodeId.isEmpty())
                        if (sameSketch && preservedBaseEtag == null && existing.baseEtag.isNotEmpty()) {
                            preservedBaseEtag = existing.baseEtag
                        }
                        sameSketch
                    }
                    val effectiveEtag = preservedBaseEtag
                        ?: params.optString("baseEtag", "").takeIf { it.isNotEmpty() && it != "null" }
                        ?: knownEtags[targetFileName]
                    if (!effectiveEtag.isNullOrEmpty() && params.optString("baseEtag", "") != effectiveEtag) {
                        params.put("baseEtag", effectiveEtag)
                        offlineMutationQueue.add(queuedMutation(method, params, params.toString()))
                        return
                    }
                }
            }
            "node.updateHeader" -> {
                if (targetNodeId.isNotEmpty()) {
                    var mergedParams: JSONObject? = null
                    offlineMutationQueue.removeAll { item ->
                        if (item.method != "node.updateHeader" || item.nodeId != targetNodeId) {
                            return@removeAll false
                        }
                        val p = runCatching { JSONObject(item.paramsJson) }.getOrNull() ?: return@removeAll false
                        val keys = params.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            p.put(k, params.opt(k))
                        }
                        mergedParams = p
                        true
                    }
                    mergedParams?.let { merged ->
                        offlineMutationQueue.add(queuedMutation(method, merged))
                        return
                    }
                }
            }
            "node.setProperty" -> {
                if (targetNodeId.isNotEmpty() && targetKey.isNotEmpty()) {
                    offlineMutationQueue.removeAll {
                        it.method == "node.setProperty" && it.nodeId == targetNodeId && it.key == targetKey
                    }
                }
            }
        }
        offlineMutationQueue.add(queuedMutation(method, params, preSerializedParams ?: params.toString()))
    }

    private fun enqueueOfflineMutation(
        method: String,
        params: JSONObject,
        preSerializedParams: String? = null
    ) {
        synchronized(queueLock) {
            enqueueEntryLocked(method, params, preSerializedParams)
            _pendingOfflineCount.value = offlineMutationQueue.size
        }
        persistOfflineQueueToDisk()
    }

    /** Returns true if the request was written to the socket. */
    private fun sendRpc(
        method: String,
        params: JSONObject,
        queueIfOffline: Boolean = false,
        preSerializedParams: String? = null,
        allowDuringHandshake: Boolean = false,
        onError: ((String) -> Unit)? = null,
        onRpcError: ((Int, String) -> Unit)? = null,
        onResult: ((JSONObject) -> Unit)? = null
    ): Boolean {
        val ws = webSocket
        val canSendNow = ws != null && (allowDuringHandshake || isConnected())
        if (!canSendNow) {
            if (queueIfOffline) {
                enqueueOfflineMutation(method, params, preSerializedParams)
            }
            return false
        }

        val id = rpcIdGenerator.getAndIncrement()
        pendingMethods[id] = method
        pendingSentAtMs[id] = System.currentTimeMillis()
        if (onResult != null) {
            pendingCallbacks[id] = onResult
        }
        if (onError != null || onRpcError != null) {
            pendingErrorCallbacks[id] = { code, msg ->
                onRpcError?.invoke(code, msg)
                onError?.invoke(msg)
            }
        }
        ensureRpcTimeoutReaperRunning()

        val payload = if (preSerializedParams != null) {
            "{\"jsonrpc\":\"2.0\",\"id\":$id,\"method\":${JSONObject.quote(method)},\"params\":$preSerializedParams}"
        } else {
            JSONObject().apply {
                put("jsonrpc", "2.0")
                put("id", id)
                put("method", method)
                put("params", params)
            }.toString()
        }
        val sent = ws!!.send(payload)
        if (!sent) {
            pendingCallbacks.remove(id)
            pendingErrorCallbacks.remove(id)
            pendingMethods.remove(id)
            pendingSentAtMs.remove(id)
            if (queueIfOffline) enqueueOfflineMutation(method, params, preSerializedParams)
        }
        return sent
    }

    /** Launches durable sequential offline queue replay. */
    private fun flushOfflineMutationQueue() {
        scope.launch {
            flushOfflineMutationQueueSuspend()
        }
    }

    /**
     * Replays queued mutations strictly sequentially in causal order and removes each item from
     * [offlineMutationQueue] + [OfflinePersistence] ONLY after Emacs acknowledges it (or rejects
     * it with a terminal non-auth JSON-RPC error such as `-32602`). If transport drops mid-replay,
     * all unacknowledged items remain durably queued for the next reconnect.
     */
    private suspend fun flushOfflineMutationQueueSuspend() {
        cacheLoaded.await()
        replayMutex.withLock {
            while (isConnected()) {
                val item = synchronized(queueLock) { offlineMutationQueue.peek() } ?: break
                val params = runCatching { JSONObject(item.paramsJson) }.getOrNull()
                if (params == null) {
                    synchronized(queueLock) {
                        offlineMutationQueue.removeIf { it.mutationId == item.mutationId }
                        _pendingOfflineCount.value = offlineMutationQueue.size
                    }
                    persistOfflineQueueToDisk()
                    continue
                }

                val isInkCommit = item.method == "ink.commit" && item.fileName.isNotEmpty()
                val replayCommitSeq = if (isInkCommit) recoveryCommitSeq.incrementAndGet() else null
                if (isInkCommit && replayCommitSeq != null) {
                    inFlightRecoverySeq[item.fileName] = replayCommitSeq
                    markInkInFlight(item.fileName, replayCommitSeq)
                }

                val ackDeferred = CompletableDeferred<ReplayOutcome>()
                val sent = sendRpc(
                    method = item.method,
                    params = params,
                    queueIfOffline = false,
                    preSerializedParams = item.paramsJson,
                    onRpcError = { code, msg ->
                        if (code == RPC_ERR_DISCONNECTED || code == RPC_ERR_TIMEOUT) {
                            ackDeferred.complete(ReplayOutcome.TransportDropped)
                        } else {
                            ackDeferred.complete(ReplayOutcome.ServerError(code, msg))
                        }
                    },
                    onResult = { result ->
                        ackDeferred.complete(ReplayOutcome.Acked(result))
                    }
                )

                if (!sent) {
                    if (isInkCommit && replayCommitSeq != null) {
                        unmarkInkInFlight(item.fileName, replayCommitSeq)
                    }
                    break
                }

                val outcome = ackDeferred.await()
                if (isInkCommit && replayCommitSeq != null) {
                    unmarkInkInFlight(item.fileName, replayCommitSeq)
                }

                when (outcome) {
                    is ReplayOutcome.Acked -> {
                        synchronized(queueLock) {
                            offlineMutationQueue.removeIf { it.mutationId == item.mutationId }
                            _pendingOfflineCount.value = offlineMutationQueue.size
                        }
                        persistOfflineQueueToDisk()
                        if (isInkCommit) {
                            onInkCommitResult(item.fileName, outcome.result, replayCommitSeq)
                        } else if (outcome.result.has("nodeId") && outcome.result.has("header")) {
                            updateActiveSnapshot(outcome.result)
                        }
                    }
                    is ReplayOutcome.ServerError -> {
                        if (outcome.code == RPC_ERR_UNAUTHENTICATED) {
                            // Auth expired/rejected: keep item queued!
                            break
                        }
                        // Terminal server-side rejection (e.g. -32602 invalid params / deleted target):
                        // drop the poisoned entry so subsequent valid mutations are not blocked forever.
                        AppLogger.w(
                            "SyncClient",
                            "Dropping rejected offline mutation ${item.method} (code=${outcome.code}): ${outcome.message}"
                        )
                        synchronized(queueLock) {
                            offlineMutationQueue.removeIf { it.mutationId == item.mutationId }
                            _pendingOfflineCount.value = offlineMutationQueue.size
                        }
                        persistOfflineQueueToDisk()
                    }
                    ReplayOutcome.TransportDropped -> {
                        // Socket dropped mid-replay: keep item and remaining queue intact!
                        break
                    }
                }
            }
        }
    }

    private fun mutateActiveSnapshotOptimistically(
        nodeId: String,
        updateSummaries: Boolean = false,
        transform: (OrgNodeSnapshot) -> OrgNodeSnapshot
    ) {
        var updatedSnapshot: OrgNodeSnapshot? = null
        _activeSnapshot.update { cur ->
            if (cur != null && cur.nodeId == nodeId) {
                transform(cur).also { updatedSnapshot = it }
            } else {
                cur
            }
        }
        updatedSnapshot?.let { saveSnapshotToCache(it, updateSummaries = updateSummaries) }
    }

    private fun updateActiveSnapshot(obj: JSONObject) {
        val prev = _activeSnapshot.value
        var etagsDirtied = false
        val parsed = OrgWireCodec.parseSnapshot(obj) { fileName, blockEtag, svgzBase64 ->
            if (!svgzBase64.isNullOrEmpty() && !hasLocalPendingInk(fileName)) {
                synchronized(sketchSvgzCacheLock) {
                    sketchSvgzCache[fileName] = svgzBase64
                }
            }
            if (!hasLocalPendingInk(fileName)) {
                if (blockEtag != null) {
                    if (knownEtags.put(fileName, blockEtag) != blockEtag) {
                        etagsDirtied = true
                    }
                } else if (svgzBase64 != null) {
                    val prevB64 = prev?.blocks
                        ?.filterIsInstance<OrgBlock.InkCanvasBlock>()
                        ?.firstOrNull { it.fileName == fileName }
                        ?.svgzBase64
                    if (prevB64 != null && prevB64 != svgzBase64) {
                        if (knownEtags.remove(fileName) != null) {
                            etagsDirtied = true
                        }
                    }
                }
            }
        }
        if (etagsDirtied) {
            persistKnownEtagsToDisk()
        }

        // A refile gives the same heading (and its sketches) a new nodeId; queued ink must follow it.
        if (prev != null && prev.nodeId != parsed.nodeId) rebindMovedSketches(prev, parsed)
        val snap = preservePendingInk(parsed)
        _activeSnapshot.value = snap
        if (prev != null && prev.nodeId == snap.nodeId) {
            val prevInk = prev.blocks.filterIsInstance<OrgBlock.InkCanvasBlock>().associateBy { it.fileName }
            for (blk in snap.blocks.filterIsInstance<OrgBlock.InkCanvasBlock>()) {
                val b64 = blk.svgzBase64 ?: continue
                if (!hasLocalPendingInk(blk.fileName) && prevInk[blk.fileName]?.svgzBase64 != b64) {
                    _sketchReloads.tryEmit(blk.fileName to b64)
                }
            }
        }
        saveSnapshotToCache(snap, updateSummaries = true)
    }

    /**
     * After a refile Emacs reports the node under a new id. Sketch file names are unique, so a sketch
     * present in both the old and new snapshot is the same one: re-point its pending/queued ink commits
     * (and conflict bookkeeping) at the new id, otherwise they'd be written back to the previous location.
     */
    private fun rebindMovedSketches(prev: OrgNodeSnapshot, next: OrgNodeSnapshot) {
        val oldId = prev.nodeId
        val newId = next.nodeId
        if (oldId.isEmpty() || newId.isEmpty()) return
        val moved = prev.blocks.filterIsInstance<OrgBlock.InkCanvasBlock>().map { it.fileName }.toSet()
            .intersect(next.blocks.filterIsInstance<OrgBlock.InkCanvasBlock>().map { it.fileName }.toSet())
        if (moved.isEmpty()) return
        for (file in moved) {
            pendingInkCommits.computeIfPresent(file) { _, p -> if (p.nodeId == oldId) p.copy(nodeId = newId) else p }
            conflictNodeIds.computeIfPresent(file) { _, id -> if (id == oldId) newId else id }
        }
        synchronized(queueLock) {
            val rebound = offlineMutationQueue.map { item ->
                if (item.nodeId == oldId && item.fileName in moved) {
                    val params = runCatching { JSONObject(item.paramsJson).put("nodeId", newId) }.getOrNull()
                    if (params != null) queuedMutation(item.method, params) else item
                } else {
                    item
                }
            }
            offlineMutationQueue.clear()
            offlineMutationQueue.addAll(rebound)
            _pendingOfflineCount.value = offlineMutationQueue.size
        }
        persistOfflineQueueToDisk()
    }

    /**
     * Sketches with uncommitted, in-flight, or queued offline strokes keep their local bytes and
     * dimensions so an echoed/pushed snapshot from Emacs never clobbers local tablet ink.
     */
    private fun preservePendingInk(snap: OrgNodeSnapshot): OrgNodeSnapshot {
        val cur = _activeSnapshot.value?.takeIf { it.nodeId == snap.nodeId } ?: return snap
        val localPendingBlocks = cur.blocks.filterIsInstance<OrgBlock.InkCanvasBlock>()
            .filter { hasLocalPendingInk(it.fileName) }
            .associateBy { it.fileName }
        val queuedInsertFileNames = synchronized(queueLock) {
            offlineMutationQueue
                .filter { it.method == "node.insertInkBlock" && it.nodeId == snap.nodeId && it.fileName.isNotEmpty() }
                .map { it.fileName }
                .toSet()
        }
        val missingQueuedBlocks = if (queuedInsertFileNames.isEmpty()) {
            emptyList()
        } else {
            val remoteNames = snap.blocks.filterIsInstance<OrgBlock.InkCanvasBlock>().map { it.fileName }.toSet()
            cur.blocks.filterIsInstance<OrgBlock.InkCanvasBlock>()
                .filter { it.fileName in queuedInsertFileNames && it.fileName !in remoteNames }
        }
        if (localPendingBlocks.isEmpty() && missingQueuedBlocks.isEmpty()) return snap
        val mergedBlocks = snap.blocks.map { blk ->
            val mine = (blk as? OrgBlock.InkCanvasBlock)?.let { localPendingBlocks[it.fileName] }
            if (mine != null) {
                blk.copy(
                    width = mine.width,
                    height = mine.height,
                    svgzBase64 = mine.svgzBase64 ?: blk.svgzBase64
                )
            } else {
                blk
            }
        } + missingQueuedBlocks
        return snap.copy(blocks = mergedBlocks)
    }

    /**
     * Persists [snapshot] to [OfflinePersistence] (coalescing rapid bursts on `Dispatchers.IO` and
     * pruning `snapshot:*` LRU entries) and optionally updates the sidebar history list.
     */
    private fun saveSnapshotToCache(snapshot: OrgNodeSnapshot, updateSummaries: Boolean = false) {
        if (updateSummaries && snapshot.nodeId.isNotEmpty()) {
            val summary = OrgWireCodec.summaryFromSnapshot(snapshot)
            val updatedHistory = (listOf(summary) + _nodeSummaries.value.filterNot { it.nodeId == snapshot.nodeId })
                .take(50)
            if (updatedHistory != _nodeSummaries.value) {
                _nodeSummaries.value = updatedHistory
                saveCachedSummariesToDisk(updatedHistory)
            }
        }

        val db = store ?: return
        latestSnapshotToSave.set(snapshot)
        if (!snapshotSaveRunning.compareAndSet(false, true)) return
        scope.launch(Dispatchers.IO) {
            cacheLoaded.await()
            var ownsLock = true
            try {
                while (true) {
                    val next = latestSnapshotToSave.getAndSet(null)
                    if (next == null) {
                        ownsLock = false
                        snapshotSaveRunning.set(false)
                        if (latestSnapshotToSave.get() != null && snapshotSaveRunning.compareAndSet(false, true)) {
                            ownsLock = true
                            continue
                        }
                        break
                    }
                    runCatching {
                        val text = OrgWireCodec.serializeSnapshot(next, HashMap(knownEtags))
                        if (next.nodeId.isNotEmpty()) {
                            db.putKv(OfflinePersistence.snapshotKey(next.nodeId), text)
                            db.putKv(OfflinePersistence.KEY_ACTIVE_NODE, next.nodeId)
                            db.pruneSnapshotsLru(OfflinePersistence.DEFAULT_MAX_SNAPSHOTS)
                        } else {
                            db.putKv(OfflinePersistence.KEY_ACTIVE_SNAPSHOT, text)
                        }
                    }
                }
            } finally {
                if (ownsLock) snapshotSaveRunning.set(false)
            }
        }
    }

    private fun persistKnownEtagsToDisk() {
        val db = store ?: return
        etagPersistDirty.set(true)
        if (!etagPersistRunning.compareAndSet(false, true)) return
        scope.launch(Dispatchers.IO) {
            cacheLoaded.await()
            try {
                while (etagPersistDirty.getAndSet(false)) {
                    runCatching {
                        val json = OrgWireCodec.serializeStringMap(HashMap(knownEtags))
                        db.putKv(OfflinePersistence.KEY_KNOWN_ETAGS, json)
                    }
                }
            } finally {
                etagPersistRunning.set(false)
                if (etagPersistDirty.get() && etagPersistRunning.compareAndSet(false, true)) {
                    persistKnownEtagsToDisk()
                }
            }
        }
    }

    private fun loadCachedSnapshotForNode(nodeId: String): OrgNodeSnapshot? {
        val db = store ?: return null
        return runCatching {
            db.getKv(OfflinePersistence.snapshotKey(nodeId))?.let { raw ->
                OrgWireCodec.parseSnapshot(raw) { fileName, blockEtag, svgzBase64 ->
                    if (blockEtag != null && !knownEtags.containsKey(fileName)) {
                        knownEtags[fileName] = blockEtag
                    }
                    if (!svgzBase64.isNullOrEmpty()) {
                        synchronized(sketchSvgzCacheLock) {
                            sketchSvgzCache[fileName] = svgzBase64
                        }
                    }
                }
            }
        }.getOrNull()
    }

    private fun saveCachedSummariesToDisk(summaries: List<OrgNodeSummary>) {
        val db = store ?: return
        scope.launch(Dispatchers.IO) {
            cacheLoaded.await()
            runCatching {
                db.putKv(OfflinePersistence.KEY_SUMMARIES, OrgWireCodec.serializeSummaryList(summaries))
            }
        }
    }

    /** Writes are serialized after `cacheLoaded` completes, so an uninitialized or older queue never overwrites SQLite. */
    private fun persistOfflineQueueToDisk() {
        val db = store ?: return
        val targetSeq = queueSeq.incrementAndGet()
        scope.launch(Dispatchers.IO) {
            cacheLoaded.await()
            synchronized(queuePersistLock) {
                val (latestSeq, snapshotQueue) = synchronized(queueLock) {
                    queueSeq.get() to offlineMutationQueue.map { it.method to it.paramsJson }
                }
                val maxSeq = maxOf(targetSeq, latestSeq)
                if (maxSeq > queueWrittenSeq) {
                    val res = runCatching { db.replaceQueue(snapshotQueue) }
                    if (res.isSuccess) {
                        queueWrittenSeq = maxSeq
                    } else {
                        AppLogger.e("SyncClient", "Failed to persist offline queue", res.exceptionOrNull())
                    }
                }
            }
        }
    }

    /** Synchronous variant used inside [loadCachedStateFromDisk] before deleting crash-recovery files. */
    private fun persistOfflineQueueToDiskSync(): Boolean {
        val db = store ?: return true
        val seq = queueSeq.incrementAndGet()
        val snapshotQueue = synchronized(queueLock) {
            offlineMutationQueue.map { it.method to it.paramsJson }
        }
        return synchronized(queuePersistLock) {
            if (seq > queueWrittenSeq) {
                val res = runCatching { db.replaceQueue(snapshotQueue) }
                if (res.isSuccess) {
                    queueWrittenSeq = seq
                    true
                } else {
                    AppLogger.e("SyncClient", "Failed to persist offline queue", res.exceptionOrNull())
                    false
                }
            } else {
                true
            }
        }
    }

    private fun loadCachedStateFromDisk() {
        val db = store ?: run {
            cacheLoaded.complete(Unit)
            return
        }
        scope.launch(Dispatchers.IO) {
            try {
                runCatching { cacheDir?.let { db.migrateLegacyJson(it) } }
                runCatching { db.pruneSnapshotsLru(OfflinePersistence.DEFAULT_MAX_SNAPSHOTS) }
                runCatching { db.pruneOrphanBlobs() }

                runCatching {
                    db.getKv(OfflinePersistence.KEY_KNOWN_ETAGS)?.let { rawEtags ->
                        for ((file, etag) in OrgWireCodec.parseStringMap(rawEtags)) {
                            knownEtags.putIfAbsent(file, etag)
                        }
                    }
                }.onFailure { AppLogger.e("SyncClient", "Failed to load known etags", it) }

                runCatching {
                    val activeJson = db.getKv(OfflinePersistence.KEY_ACTIVE_NODE)
                        ?.let { db.getKv(OfflinePersistence.snapshotKey(it)) }
                        ?: db.getKv(OfflinePersistence.KEY_ACTIVE_SNAPSHOT)
                    activeJson?.let { raw ->
                        val parsed = OrgWireCodec.parseSnapshot(raw) { fileName, blockEtag, svgzBase64 ->
                            if (blockEtag != null) knownEtags.putIfAbsent(fileName, blockEtag)
                            if (!svgzBase64.isNullOrEmpty()) {
                                synchronized(sketchSvgzCacheLock) {
                                    sketchSvgzCache[fileName] = svgzBase64
                                }
                            }
                        }
                        // Do not overwrite live data that already arrived before disk load finished.
                        _activeSnapshot.compareAndSet(null, parsed)
                    }
                }.onFailure { AppLogger.e("SyncClient", "Failed to load cached snapshot", it) }

                runCatching {
                    db.getKv(OfflinePersistence.KEY_SUMMARIES)?.let { text ->
                        val loaded = OrgWireCodec.parseSummaryList(text).take(50)
                        if (loaded.isNotEmpty() && _nodeSummaries.value.isEmpty()) {
                            _nodeSummaries.compareAndSet(emptyList(), loaded)
                        }
                    }
                }.onFailure { AppLogger.e("SyncClient", "Failed to load cached summaries", it) }

                runCatching {
                    val persistedEntries = db.loadQueue()
                    if (persistedEntries.isNotEmpty()) {
                        synchronized(queueLock) {
                            // Preserve causal order: SQLite persisted entries first, followed by any
                            // mutations that were enqueued in-memory during startup before disk load finished.
                            val earlyInMemory = offlineMutationQueue.toList()
                            offlineMutationQueue.clear()
                            for ((method, paramsJson) in persistedEntries) {
                                val parsedParams = runCatching { JSONObject(paramsJson) }.getOrNull()
                                if (parsedParams != null) {
                                    enqueueEntryLocked(method, parsedParams, paramsJson)
                                } else {
                                    offlineMutationQueue.add(QueuedMutation(method = method, paramsJson = paramsJson))
                                }
                            }
                            for (early in earlyInMemory) {
                                val parsedParams = runCatching { JSONObject(early.paramsJson) }.getOrNull()
                                if (parsedParams != null) {
                                    enqueueEntryLocked(early.method, parsedParams, early.paramsJson)
                                } else {
                                    offlineMutationQueue.add(early)
                                }
                            }
                            _pendingOfflineCount.value = offlineMutationQueue.size
                        }
                    }
                }.onFailure { AppLogger.e("SyncClient", "Failed to load offline mutation queue", it) }

                runCatching {
                    restoreRecoverySnapshots()
                }.onFailure { AppLogger.e("SyncClient", "Failed to restore recovery snapshots", it) }
            } finally {
                cacheLoaded.complete(Unit)
            }

            if (isConnected() && synchronized(queueLock) { offlineMutationQueue.isNotEmpty() }) {
                flushOfflineMutationQueueSuspend()
            }
        }
    }

    private fun handleIncomingMessage(text: String) {
        val msg = JSONObject(text)
        if (msg.has("id") && msg.has("result")) {
            val id = msg.getInt("id")
            val result = msg.optJSONObject("result") ?: JSONObject()
            pendingSentAtMs.remove(id)
            pendingMethods.remove(id)
            pendingErrorCallbacks.remove(id)
            pendingCallbacks.remove(id)?.invoke(result)
        } else if (msg.has("id") && msg.has("error")) {
            val id = msg.getInt("id")
            val errObj = msg.optJSONObject("error")
            val errCode = errObj?.optInt("code", -32000) ?: -32000
            val errMsg = errObj?.optString("message") ?: "RPC Error"
            AppLogger.e("EmacsSyncClient", "RPC id $id returned error ($errCode): $errMsg")
            pendingSentAtMs.remove(id)
            pendingCallbacks.remove(id)
            val failedMethod = pendingMethods.remove(id)
            pendingErrorCallbacks.remove(id)?.invoke(errCode, errMsg)

            if (errCode == RPC_ERR_UNAUTHENTICATED && failedMethod != "session.hello") {
                authFailed = true
                sessionEstablished = false
                reconnectJob?.cancel()
                val ws = webSocket
                webSocket = null
                connectGeneration.incrementAndGet()
                _lastErrorMessage.value = "Authentication failed: $errMsg"
                _connectionState.value = ConnectionState.ERROR
                failPendingRpcs(errCode, "Authentication failed: $errMsg")
                runCatching { ws?.close(1008, "Authentication failed") }
                return
            }

            // Re-fetch the node after a failed mutation to resync the UI; never after a failed read
            // (that would loop on a missing node) or a streaming ink call.
            val isMutation = failedMethod != null && failedMethod.startsWith("node.") &&
                failedMethod != "node.get" && failedMethod != "node.list"
            if (isMutation) {
                _activeSnapshot.value?.nodeId?.let { nid ->
                    if (nid.isNotEmpty()) {
                        fetchNode(nid)
                    }
                }
            }
        } else if (msg.has("method")) {
            when (msg.getString("method")) {
                "emacs.focusNode", "emacs.nodeModified" -> {
                    val params = msg.optJSONObject("params") ?: return
                    updateActiveSnapshot(params)
                }
                "emacs.zoomInkBlock" -> {
                    val params = msg.optJSONObject("params") ?: return
                    params.optJSONObject("snapshot")?.let { snapObj ->
                        updateActiveSnapshot(snapObj)
                    }
                    val targetFile = params.optString("fileName", "")
                    if (targetFile.isNotEmpty()) {
                        _zoomedInkBlockTarget.value = targetFile
                    }
                }
                "presence.update" -> {
                    val params = msg.optJSONObject("params") ?: return
                    val arr = params.optJSONArray("clients") ?: JSONArray()
                    _presence.value = (0 until arr.length()).mapNotNull { idx ->
                        val o = arr.optJSONObject(idx) ?: return@mapNotNull null
                        PresenceClient(
                            id = o.optString("id"),
                            name = o.optString("name", "client"),
                            nodeId = o.optString("node").takeIf { n -> n.isNotEmpty() && n != "null" }
                        )
                    }
                }
                "emacs.themeChanged" -> {
                    val params = msg.optJSONObject("params") ?: return
                    applyRemoteEmacsTheme(params, isExplicitThemeChange = true)
                }
            }
        }
    }

    init {
        appContext?.let { AppLogger.load(it) }
        loadCachedStateFromDisk()
    }
}
