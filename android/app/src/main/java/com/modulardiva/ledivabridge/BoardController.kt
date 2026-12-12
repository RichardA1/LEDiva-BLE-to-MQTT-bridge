package com.modulardiva.ledivabridge

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import android.os.SystemClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.future.await
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import no.nordicsemi.android.ble.observer.ConnectionObserver
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import androidx.core.content.ContextCompat
import kotlin.coroutines.resume

enum class LinkState { DISCONNECTED, CONNECTING, READY }

enum class MqttState { DISCONNECTED, CONNECTING, CONNECTED }

/** Results of one kind of connection test on one board (BLE-only or full MQTT path). */
data class LinkTest(
    val lastMs: Long? = null,
    val sent: Int = 0,
    val ok: Int = 0,
    /** e.g. "10/10 ok · 38/45/61 ms" */
    val result: String? = null,
    val running: Boolean = false,
)

data class BoardUi(
    val id: String,
    val mac: String,
    val state: LinkState = LinkState.DISCONNECTED,
    val lastMessage: String? = null,
    /** LED state as last reported by the board (null = unknown). */
    val ledOn: Boolean? = null,
    /** app → BLE → board → BLE → app */
    val ble: LinkTest = LinkTest(),
    /** app → broker → app → BLE → board → BLE → app → broker → app */
    val mqtt: LinkTest = LinkTest(),
)

data class MqttUi(
    val state: MqttState = MqttState.DISCONNECTED,
    val detail: String? = null,
    val url: String = "",
    val sent: Int = 0,
    val received: Int = 0,
    /** Broker echo test: phone → broker → phone. */
    val echo: LinkTest = LinkTest(),
)

data class FoundBoard(val id: String, val mac: String, val rssi: Int)

data class LogLine(val time: String, val boardId: String, val direction: String, val text: String)

enum class TestPath { BLE, MQTT }

/**
 * Owns everything: scanning, the saved board list, one BLE connection per board,
 * the MQTT connection, the bridge between them, the tests and the log.
 * App-wide singleton so connections survive screen rotation (Phase 6 moves it into a
 * foreground service). Everything runs on the main thread.
 */
@SuppressLint("MissingPermission") // MainActivity only calls in here after permissions are granted
class BoardController private constructor(private val context: Context) : MqttBridge.Listener {

    companion object {
        @Volatile private var instance: BoardController? = null
        fun get(context: Context): BoardController =
            instance ?: synchronized(this) {
                instance ?: BoardController(context.applicationContext).also { instance = it }
            }

        private const val SCAN_MS = 10_000L
        private const val MIN_BACKOFF_MS = 2_000L
        private const val MAX_BACKOFF_MS = 60_000L
        private const val MAX_LOG = 300
        private const val BLE_TIMEOUT_MS = 3_000L
        private const val MQTT_TIMEOUT_MS = 6_000L
        private const val MAX_MSG_BYTES = 200
        const val BURST_COUNT = 10
    }

    // ------------------------------------------------------------------ state

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val registry = BoardRegistry(context)
    val settings = SettingsStore(context)
    private val adapter: BluetoothAdapter? =
        context.getSystemService(BluetoothManager::class.java)?.adapter

    private val managers = mutableMapOf<String, LedivaBleManager>()
    private val nextAttemptAt = mutableMapOf<String, Long>()
    private val backoff = mutableMapOf<String, Long>()

    private val _boards = MutableStateFlow(registry.load().map { BoardUi(it.id, it.mac) })
    val boards: StateFlow<List<BoardUi>> = _boards.asStateFlow()

    private val _found = MutableStateFlow<List<FoundBoard>>(emptyList())
    val found: StateFlow<List<FoundBoard>> = _found.asStateFlow()

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    private val _autoConnect = MutableStateFlow(false)
    val autoConnect: StateFlow<Boolean> = _autoConnect.asStateFlow()

    private val _log = MutableStateFlow<List<LogLine>>(emptyList())
    val log: StateFlow<List<LogLine>> = _log.asStateFlow()

    private val _mqttSettings = MutableStateFlow(settings.loadMqtt())
    val mqttSettings: StateFlow<MqttSettings> = _mqttSettings.asStateFlow()

    private val _mqtt = MutableStateFlow(MqttUi(url = _mqttSettings.value.url))
    val mqtt: StateFlow<MqttUi> = _mqtt.asStateFlow()

    private val _theme = MutableStateFlow(settings.themeMode)
    val theme: StateFlow<ThemeMode> = _theme.asStateFlow()

    private var supervisor: Job? = null
    private var scanStopJob: Job? = null
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    val isBluetoothOn: Boolean get() = adapter?.isEnabled == true
    val phoneId: String get() = settings.phoneId

    // ------------------------------------------------------------------ MQTT topics

    private fun downTopic(id: String) = "lediva/$id/down"
    private fun upTopic(id: String) = "lediva/$id/up"
    private fun statusTopic(id: String) = "lediva/$id/status"
    private val bridgeStatusTopic get() = "lediva/bridge/$phoneId/status"
    private val echoTopic get() = "lediva/bridge/$phoneId/echo"
    private val clientId get() = "lediva-bridge-$phoneId"

    private val mqttClient = MqttBridge(this)

    // ------------------------------------------------------------------ log

    fun log(boardId: String, direction: String, text: String) {
        val line = LogLine(timeFmt.format(Date()), boardId, direction, text)
        _log.update { (listOf(line) + it).take(MAX_LOG) }
    }

    fun clearLog() { _log.value = emptyList() }

    // ------------------------------------------------------------------ settings

    fun setTheme(mode: ThemeMode) {
        settings.themeMode = mode
        _theme.value = mode
    }

    /** password = null keeps the stored password. Reconnects if MQTT was connected. */
    fun saveMqttSettings(s: MqttSettings, password: String?) {
        settings.saveMqtt(s, password)
        _mqttSettings.value = settings.loadMqtt()
        _mqtt.update { it.copy(url = _mqttSettings.value.url) }
        log("app", "i", "MQTT settings saved")
        if (_mqtt.value.state != MqttState.DISCONNECTED) {
            mqttClient.disconnect(bridgeStatusTopic)
            connectMqtt()
        }
    }

    // ------------------------------------------------------------------ scanning

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            // The name arrives in the scan response; results without it are skipped
            // and the merged result (advert + scan response) follows shortly after.
            val name = result.scanRecord?.deviceName ?: return
            if (!name.startsWith(Uuids.NAME_PREFIX)) return
            val board = FoundBoard(name.removePrefix(Uuids.NAME_PREFIX), result.device.address, result.rssi)
            _found.update { list -> (list.filterNot { it.mac == board.mac } + board).sortedBy { it.id } }
        }

        override fun onScanFailed(errorCode: Int) {
            log("app", "!", "Scan failed (error $errorCode)")
            _scanning.value = false
        }
    }

    fun startScan() {
        val scanner = adapter?.bluetoothLeScanner
        if (scanner == null || !isBluetoothOn) {
            log("app", "!", "Bluetooth is off")
            return
        }
        if (_scanning.value) return
        _found.value = emptyList()
        val filters = listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(Uuids.SERVICE)).build())
        val scanSettings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(filters, scanSettings, scanCallback)
        _scanning.value = true
        log("app", "i", "Scanning for ${SCAN_MS / 1000} s… (connected boards don't advertise, so they won't appear)")
        scanStopJob = scope.launch { delay(SCAN_MS); stopScan() }
    }

    fun stopScan() {
        scanStopJob?.cancel()
        if (!_scanning.value) return
        runCatching { adapter?.bluetoothLeScanner?.stopScan(scanCallback) }
        _scanning.value = false
        log("app", "i", "Scan finished: ${_found.value.size} LEDiva board(s) found")
    }

    // ------------------------------------------------------------------ registry

    fun addBoard(found: FoundBoard) {
        val current = _boards.value
        if (current.any { it.mac == found.mac }) return
        if (current.size >= Uuids.MAX_BOARDS) {
            log("app", "!", "Already ${Uuids.MAX_BOARDS} boards — remove one first")
            return
        }
        _boards.value = (current + BoardUi(found.id, found.mac)).sortedBy { it.id }
        persist()
        log(found.id, "i", "Added (${found.mac})")
        publishBoardStatus(found.id, online = false)
    }

    fun removeBoard(id: String) {
        managers.remove(id)?.let { manager ->
            manager.disconnect().enqueue()
            manager.close()
        }
        nextAttemptAt.remove(id)
        backoff.remove(id)
        _boards.update { list -> list.filterNot { it.id == id } }
        persist()
        publishBoardStatus(id, online = false)
        log(id, "i", "Removed")
    }

    private fun persist() = registry.save(_boards.value.map { SavedBoard(it.id, it.mac) })

    private fun board(id: String): BoardUi? = _boards.value.find { it.id == id }

    // ------------------------------------------------------------------ BLE connections

    /**
     * Keeps every saved board connected. Boards are connected ONE AT A TIME: each finishes
     * connecting, MTU, service discovery and notification setup before the next starts,
     * because Android's Bluetooth stack is unreliable with parallel connection attempts.
     * A board that fails or drops is retried with a growing delay (2 s → 60 s).
     */
    fun startAutoConnect() {
        if (supervisor?.isActive == true) return
        _autoConnect.value = true
        settings.boardsWanted = true
        updateService()
        log("app", "i", "Connecting to saved boards…")
        supervisor = scope.launch {
            while (isActive) {
                if (isBluetoothOn && !_scanning.value) {
                    for (b in _boards.value) {
                        if (!isActive) break
                        val current = board(b.id) ?: continue
                        val due = nextAttemptAt[b.id] ?: 0L
                        if (current.state == LinkState.DISCONNECTED && SystemClock.elapsedRealtime() >= due) {
                            connectOne(current)
                        }
                    }
                }
                delay(1_000)
            }
        }
    }

    fun stopAutoConnect() {
        supervisor?.cancel()
        supervisor = null
        _autoConnect.value = false
        settings.boardsWanted = false
        managers.values.forEach { it.disconnect().enqueue() }
        log("app", "i", "Disconnected all boards")
        updateService()
    }

    private suspend fun connectOne(b: BoardUi): Boolean {
        val device: BluetoothDevice = try {
            adapter?.getRemoteDevice(b.mac) ?: return false
        } catch (e: IllegalArgumentException) {
            log(b.id, "!", "Bad address ${b.mac}")
            return false
        }
        val manager = managers.getOrPut(b.id) { createManager(b.id) }
        setState(b.id, LinkState.CONNECTING)

        val ok = suspendCancellableCoroutine { cont ->
            manager.connect(device)
                .retry(2, 300)
                .useAutoConnect(false)
                .timeout(15_000)
                .done { if (cont.isActive) cont.resume(true) }      // fires once initialize() is complete
                .fail { _, status ->
                    log(b.id, "!", "Connect failed (status $status)")
                    if (cont.isActive) cont.resume(false)
                }
                .enqueue()
        }

        if (ok) {
            backoff.remove(b.id)
            nextAttemptAt.remove(b.id)
        } else {
            scheduleRetry(b.id)
            setState(b.id, LinkState.DISCONNECTED)
        }
        return ok
    }

    private fun scheduleRetry(id: String) {
        val wait = ((backoff[id] ?: (MIN_BACKOFF_MS / 2)) * 2).coerceAtMost(MAX_BACKOFF_MS)
        backoff[id] = wait
        nextAttemptAt[id] = SystemClock.elapsedRealtime() + wait
        log(id, "i", "Retrying in ${wait / 1000} s")
    }

    private fun createManager(id: String): LedivaBleManager =
        LedivaBleManager(context, id).apply {
            onMessage = { text -> handleBoardMessage(id, text) }
            setConnectionObserver(object : ConnectionObserver {
                override fun onDeviceConnecting(device: BluetoothDevice) = setState(id, LinkState.CONNECTING)
                override fun onDeviceConnected(device: BluetoothDevice) {
                    log(id, "i", "Connected, setting up…")
                }
                override fun onDeviceFailedToConnect(device: BluetoothDevice, reason: Int) =
                    setState(id, LinkState.DISCONNECTED)
                override fun onDeviceReady(device: BluetoothDevice) {
                    setState(id, LinkState.READY)
                    log(id, "i", "Ready")
                }
                override fun onDeviceDisconnecting(device: BluetoothDevice) {}
                override fun onDeviceDisconnected(device: BluetoothDevice, reason: Int) {
                    val wasReady = board(id)?.state == LinkState.READY
                    setState(id, LinkState.DISCONNECTED)
                    if (wasReady) {
                        log(id, "!", "Disconnected (reason $reason)")
                        if (_autoConnect.value) scheduleRetry(id)
                    }
                }
            })
        }

    private fun setState(id: String, state: LinkState) {
        val before = board(id)?.state
        updateBoard(id) { it.copy(state = state) }
        if (state == LinkState.DISCONNECTED) {
            pendingBle.remove(id)?.result?.complete(null)   // a lost link fails the ping in flight
        }
        // Tell the broker when a board's link really comes up or goes down.
        if (state == LinkState.READY && before != LinkState.READY) publishBoardStatus(id, online = true)
        if (state == LinkState.DISCONNECTED && before == LinkState.READY) publishBoardStatus(id, online = false)
    }

    private fun updateBoard(id: String, change: (BoardUi) -> BoardUi) {
        _boards.update { list -> list.map { if (it.id == id) change(it) else it } }
    }

    private fun readyIds(): List<String> =
        _boards.value.filter { it.state == LinkState.READY }.map { it.id }

    // ------------------------------------------------------------------ board → app (→ MQTT)

    /** Every message from a board lands here. */
    private fun handleBoardMessage(id: String, text: String) {
        val json = runCatching { JSONObject(text) }.getOrNull()

        // A reply to one of OUR local BLE pings: finish the test, don't forward it.
        if (json != null && json.optString("t") == "pong") {
            val pending = pendingBle[id]
            if (pending != null && json.optInt("n", -1) == pending.n) {
                pendingBle.remove(id)
                val rtt = SystemClock.elapsedRealtime() - pending.sentAt
                updateBoard(id) { it.copy(ble = it.ble.copy(lastMs = rtt, ok = it.ble.ok + 1), lastMessage = text) }
                log(id, "←", "$text  (BLE ${rtt} ms)")
                pending.result.complete(rtt)
                return
            }
        }

        val led: Boolean? = when {
            json == null -> null
            json.optString("t") == "ack" && json.optString("cmd") in setOf("led", "toggle") -> json.optInt("v") == 1
            json.optString("t") == "status" && json.has("led") -> json.optInt("led") == 1
            else -> null
        }
        updateBoard(id) { it.copy(lastMessage = text, ledOn = led ?: it.ledOn) }
        log(id, "←", text)

        // Bridge: everything else goes up to the broker.
        if (mqttClient.publish(upTopic(id), text) != null) {
            _mqtt.update { it.copy(sent = it.sent + 1) }
        }
    }

    // ------------------------------------------------------------------ sending to boards

    fun send(id: String, text: String, source: String = "") {
        val manager = managers[id]
        if (manager == null || board(id)?.state != LinkState.READY) {
            log(id, "!", "Not connected")
            return
        }
        log(id, "→", source + text)
        manager.send(text) { ok -> if (!ok) log(id, "!", "Write failed") }
    }

    // ------------------------------------------------------------------ MQTT connection

    fun connectMqtt() {
        val s = _mqttSettings.value
        val password = settings.password()
        when {
            s.host.isBlank() -> { log("mqtt", "!", "Set the broker host in Settings"); return }
            s.username.isBlank() -> { log("mqtt", "!", "Set the MQTT username in Settings"); return }
            password.isNullOrEmpty() -> { log("mqtt", "!", "Set the MQTT password in Settings"); return }
        }
        _mqtt.update { it.copy(state = MqttState.CONNECTING, detail = null, url = s.url) }
        settings.mqttWanted = true
        updateService()
        log("mqtt", "i", "Connecting to ${s.url} as ${s.username} (client $clientId)")
        mqttClient.connect(s, password!!, clientId, bridgeStatusTopic)
    }

    fun disconnectMqtt() {
        mqttClient.disconnect(bridgeStatusTopic)
        _mqtt.update { it.copy(state = MqttState.DISCONNECTED, detail = null) }
        settings.mqttWanted = false
        log("mqtt", "i", "Disconnected (published offline)")
        updateService()
    }

    override fun onMqttConnected() {
        _mqtt.update { it.copy(state = MqttState.CONNECTED, detail = null) }
        log("mqtt", "i", "Connected")
        subscribeAndReport("lediva/+/down")
        subscribeAndReport(echoTopic)
        // Re-subscribe to any "up" topics a running test is watching.
        upWatchers.keys.forEach { mqttClient.subscribe(upTopic(it)) }
        mqttClient.publish(bridgeStatusTopic, "online", retain = true)
        // Republish the real state of every board (fixes stale retained values).
        _boards.value.forEach { publishBoardStatus(it.id, it.state == LinkState.READY) }
    }

    override fun onMqttDisconnected(reason: String?, willRetry: Boolean) {
        if (reason == null && !willRetry) return       // we asked for it; already handled
        _mqtt.update {
            it.copy(state = if (willRetry) MqttState.CONNECTING else MqttState.DISCONNECTED, detail = reason)
        }
        log("mqtt", "!", (reason ?: "Disconnected") + if (willRetry) " — reconnecting…" else "")
        if (!willRetry) {               // e.g. wrong password: stop trying until the user connects again
            settings.mqttWanted = false
            updateService()
        }
        pendingMqtt.values.forEach { it.result.complete(null) }
        pendingMqtt.clear()
        pendingEcho?.result?.complete(null)
        pendingEcho = null
    }

    private val downRegex = Regex("^lediva/([^/]+)/down$")
    private val upRegex = Regex("^lediva/([^/]+)/up$")

    /** MQTT → app. Commands are forwarded to the board(s); test replies are matched here. */
    override fun onMqttMessage(topic: String, payload: String) {
        _mqtt.update { it.copy(received = it.received + 1) }

        if (topic == echoTopic) {
            val n = runCatching { JSONObject(payload).optInt("n", -1) }.getOrDefault(-1)
            val pending = pendingEcho
            if (pending != null && n == pending.n) {
                pendingEcho = null
                pending.result.complete(SystemClock.elapsedRealtime() - pending.sentAt)
            }
            return
        }

        downRegex.find(topic)?.let { m ->
            // Board IDs are upper-case hex ("D63D"); accept "d63d" too.
            val raw = m.groupValues[1]
            val target = if (raw.equals("all", ignoreCase = true)) "all" else raw.uppercase()
            log(target, "⇣", "[mqtt] $topic  $payload")
            if (payload.toByteArray(Charsets.UTF_8).size > MAX_MSG_BYTES) {
                log(target, "!", "MQTT command over $MAX_MSG_BYTES bytes, ignored")
                if (target != "all") mqttError(target, "too long")
                return
            }
            if (target == "all") {
                readyIds().forEach { send(it, payload, source = "[mqtt] ") }
                if (readyIds().isEmpty()) log("all", "!", "[mqtt] no boards connected")
            } else if (board(target) != null) {
                if (board(target)?.state == LinkState.READY) send(target, payload, source = "[mqtt] ")
                else { log(target, "!", "[mqtt] command for a board that isn't connected"); mqttError(target, "board not connected") }
            } else {
                // Not one of this phone's boards (another bridge may serve it), so not forwarded.
                val mine = _boards.value.joinToString { it.id }.ifEmpty { "none" }
                log(target, "!", "[mqtt] not forwarded: '$raw' isn't in this phone's list ($mine)")
            }
            return
        }

        upRegex.find(topic)?.let { m ->
            val id = m.groupValues[1]
            val json = runCatching { JSONObject(payload) }.getOrNull() ?: return
            val pending = pendingMqtt[id]
            if (json.optString("t") == "pong" && pending != null && json.optInt("n", -1) == pending.n) {
                pendingMqtt.remove(id)
                pending.result.complete(SystemClock.elapsedRealtime() - pending.sentAt)
            }
        }
    }

    /** Subscribe and log whether the broker accepted it (a refused one usually means the ACL). */
    private fun subscribeAndReport(filter: String) {
        val future = mqttClient.subscribe(filter)
        if (future == null) { log("mqtt", "!", "Can't subscribe to $filter: not connected"); return }
        future.whenComplete { ack, error ->
            scope.launch {
                when {
                    error != null -> log("mqtt", "!", "Subscribe to $filter failed: ${error.message}")
                    ack.reasonCodes.any { it.isError } ->
                        log("mqtt", "!", "Broker refused subscription to $filter (${ack.reasonCodes.joinToString()}) — check the Mosquitto ACL")
                    else -> log("mqtt", "i", "Subscribed to $filter")
                }
            }
        }
    }

    private fun mqttError(id: String, msg: String) {
        mqttClient.publish(upTopic(id), """{"t":"err","msg":"$msg","src":"bridge"}""")
    }

    private fun publishBoardStatus(id: String, online: Boolean) {
        mqttClient.publish(statusTopic(id), if (online) "online" else "offline", retain = true)
    }

    // ------------------------------------------------------------------ background service

    private fun hasBluetoothPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

    /** The service runs whenever the boards or MQTT are switched on, and stops when both are off. */
    private fun updateService() {
        val wanted = settings.boardsWanted || settings.mqttWanted
        when {
            wanted && !BridgeService.isRunning && hasBluetoothPermission() ->
                runCatching { BridgeService.start(context) }
                    .onFailure { log("app", "!", "Couldn't start background service: ${it.message}") }
            !wanted && BridgeService.isRunning -> BridgeService.stop(context)
        }
    }

    /** Turn everything off (notification Stop button). */
    fun stopBridge() {
        stopAutoConnect()
        if (_mqtt.value.state != MqttState.DISCONNECTED) disconnectMqtt()
        settings.boardsWanted = false
        settings.mqttWanted = false
        updateService()
    }

    /**
     * Pick up where we left off: after Android restarted the app, or when the app is opened
     * again. Safe to call repeatedly.
     */
    fun resumeIfWanted() {
        if (settings.boardsWanted && hasBluetoothPermission() && !_autoConnect.value) startAutoConnect()
        if (settings.mqttWanted && _mqtt.value.state == MqttState.DISCONNECTED) connectMqtt()
    }

    // ------------------------------------------------------------------ simple controls

    fun setLed(id: String, on: Boolean) = send(id, """{"cmd":"led","v":${if (on) 1 else 0}}""")
    fun toggle(id: String) = send(id, """{"cmd":"toggle"}""")
    fun status(id: String) = send(id, """{"cmd":"status"}""")
    fun blink(id: String, times: Int = 3) = send(id, """{"cmd":"blink","v":$times}""")

    fun setLedAll(on: Boolean) = readyIds().forEach { setLed(it, on) }
    fun blinkAll() = readyIds().forEach { blink(it) }
    fun statusAll() = readyIds().forEach { status(it) }

    // ------------------------------------------------------------------ connection tests

    private class Pending(val n: Int, val sentAt: Long, val result: CompletableDeferred<Long?>)
    private val pendingBle = mutableMapOf<String, Pending>()
    private val pendingMqtt = mutableMapOf<String, Pending>()
    private var pendingEcho: Pending? = null
    private var seq = 0

    /** Boards whose "up" topic a running MQTT test is subscribed to, with a use count. */
    private val upWatchers = mutableMapOf<String, Int>()

    private suspend fun watchUp(id: String): Boolean {
        val count = upWatchers[id] ?: 0
        upWatchers[id] = count + 1
        if (count > 0) return true
        return runCatching { mqttClient.subscribe(upTopic(id))?.await() != null }.getOrDefault(false)
    }

    private fun unwatchUp(id: String) {
        val count = (upWatchers[id] ?: 1) - 1
        if (count <= 0) {
            upWatchers.remove(id)
            mqttClient.unsubscribe(upTopic(id))
        } else {
            upWatchers[id] = count
        }
    }

    /** BLE round trip: app → board → app. Returns ms, or null on timeout / lost link. */
    private suspend fun blePingOnce(id: String): Long? {
        if (board(id)?.state != LinkState.READY) return null
        pendingBle.remove(id)?.result?.complete(null)
        val p = Pending(++seq, SystemClock.elapsedRealtime(), CompletableDeferred())
        pendingBle[id] = p
        updateBoard(id) { it.copy(ble = it.ble.copy(sent = it.ble.sent + 1)) }
        send(id, """{"cmd":"ping","n":${p.n}}""")

        val rtt = withTimeoutOrNull(BLE_TIMEOUT_MS) { p.result.await() }
        if (rtt == null) {
            if (pendingBle[id] === p) pendingBle.remove(id)
            updateBoard(id) { it.copy(ble = it.ble.copy(lastMs = null)) }
            log(id, "!", "BLE ping ${p.n}: no reply within ${BLE_TIMEOUT_MS / 1000} s")
        }
        return rtt
    }

    /**
     * Full MQTT path: publish {"cmd":"ping"} to lediva/<id>/down on the broker. It comes
     * back to this app through its lediva/+/down subscription, goes to the board over BLE,
     * and the board's pong is published to lediva/<id>/up, which we watch during the test.
     * Caller must have called watchUp(id).
     */
    private suspend fun mqttPingOnce(id: String): Long? {
        if (_mqtt.value.state != MqttState.CONNECTED || board(id)?.state != LinkState.READY) return null
        pendingMqtt.remove(id)?.result?.complete(null)
        val p = Pending(++seq, SystemClock.elapsedRealtime(), CompletableDeferred())
        pendingMqtt[id] = p
        updateBoard(id) { it.copy(mqtt = it.mqtt.copy(sent = it.mqtt.sent + 1)) }
        log(id, "⇡", "[mqtt test] ping ${p.n} → ${downTopic(id)}")
        if (mqttClient.publish(downTopic(id), """{"cmd":"ping","n":${p.n}}""") == null) {
            pendingMqtt.remove(id)
            return null
        }
        _mqtt.update { it.copy(sent = it.sent + 1) }

        val rtt = withTimeoutOrNull(MQTT_TIMEOUT_MS) { p.result.await() }
        if (rtt == null) {
            if (pendingMqtt[id] === p) pendingMqtt.remove(id)
            updateBoard(id) { it.copy(mqtt = it.mqtt.copy(lastMs = null)) }
            log(id, "!", "MQTT ping ${p.n}: no reply within ${MQTT_TIMEOUT_MS / 1000} s")
        } else {
            updateBoard(id) { it.copy(mqtt = it.mqtt.copy(lastMs = rtt, ok = it.mqtt.ok + 1)) }
            log(id, "⇣", "[mqtt test] pong ${p.n} via ${upTopic(id)}  (MQTT ${rtt} ms)")
        }
        return rtt
    }

    private fun canTest(id: String, path: TestPath): Boolean {
        val b = board(id) ?: return false
        if (b.state != LinkState.READY) return false
        if (path == TestPath.MQTT && _mqtt.value.state != MqttState.CONNECTED) {
            log(id, "!", "MQTT isn't connected")
            return false
        }
        val running = if (path == TestPath.BLE) b.ble.running else b.mqtt.running
        return !running
    }

    private fun setTest(id: String, path: TestPath, change: (LinkTest) -> LinkTest) = updateBoard(id) {
        if (path == TestPath.BLE) it.copy(ble = change(it.ble)) else it.copy(mqtt = change(it.mqtt))
    }

    /** count = 1: a single ping. count > 1: a burst, with a summary. */
    fun runPing(id: String, path: TestPath, count: Int = 1) {
        if (!canTest(id, path)) return
        scope.launch {
            setTest(id, path) { it.copy(running = true, result = if (count > 1) "Testing…" else it.result) }
            if (path == TestPath.MQTT) watchUp(id)
            val times = mutableListOf<Long>()
            repeat(count) { i ->
                val rtt = if (path == TestPath.BLE) blePingOnce(id) else mqttPingOnce(id)
                rtt?.let { times += it }
                if (i < count - 1) delay(150)
            }
            if (path == TestPath.MQTT) unwatchUp(id)
            val summary = if (count > 1) summarize(times, count) else null
            setTest(id, path) { it.copy(running = false, result = summary ?: it.result) }
            summary?.let { log(id, "i", "${path.name} test: $it (min/avg/max)") }
        }
    }

    fun runPingAll(path: TestPath, count: Int = 1) = readyIds().forEach { runPing(it, path, count) }

    /** Broker echo: phone → broker → phone, no boards involved. */
    fun runEcho(count: Int = BURST_COUNT) {
        if (_mqtt.value.state != MqttState.CONNECTED) { log("mqtt", "!", "MQTT isn't connected"); return }
        if (_mqtt.value.echo.running) return
        scope.launch {
            _mqtt.update { it.copy(echo = it.echo.copy(running = true, result = "Testing…")) }
            val times = mutableListOf<Long>()
            repeat(count) { i ->
                val p = Pending(++seq, SystemClock.elapsedRealtime(), CompletableDeferred())
                pendingEcho = p
                _mqtt.update { it.copy(echo = it.echo.copy(sent = it.echo.sent + 1)) }
                val rtt = if (mqttClient.publish(echoTopic, """{"n":${p.n}}""") != null) {
                    withTimeoutOrNull(MQTT_TIMEOUT_MS) { p.result.await() }
                } else null
                if (pendingEcho === p) pendingEcho = null
                if (rtt != null) {
                    times += rtt
                    _mqtt.update { it.copy(echo = it.echo.copy(lastMs = rtt, ok = it.echo.ok + 1)) }
                }
                if (i < count - 1) delay(150)
            }
            val summary = summarize(times, count)
            _mqtt.update { it.copy(echo = it.echo.copy(running = false, result = summary)) }
            log("mqtt", "i", "Broker echo: $summary (min/avg/max)")
        }
    }

    private fun summarize(times: List<Long>, count: Int): String =
        if (times.isEmpty()) "0/$count ok"
        else "${times.size}/$count ok · ${times.min()}/${times.average().toLong()}/${times.max()} ms"

    fun resetStats() {
        _boards.update { list -> list.map { it.copy(ble = LinkTest(), mqtt = LinkTest()) } }
        _mqtt.update { it.copy(echo = LinkTest(), sent = 0, received = 0) }
    }
}
