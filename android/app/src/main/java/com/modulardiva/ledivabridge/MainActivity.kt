package com.modulardiva.ledivabridge

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import android.graphics.Color as AndroidColor
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {

    private val requiredPermissions: Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION) // Android 11 and older need location to scan
        }

    private fun hasPermissions() = requiredPermissions.all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    /** Asked for together with Bluetooth; the app works without it, but the status notification is hidden. */
    private val permissionsToAsk: Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            requiredPermissions + Manifest.permission.POST_NOTIFICATIONS
        else requiredPermissions

    private fun isUnrestricted(): Boolean =
        (getSystemService(POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(packageName)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val controller = BoardController.get(this)

        if (savedInstanceState == null) {
            // Pick up where we left off (boards and/or MQTT that were switched on before).
            if (hasPermissions()) controller.resumeIfWanted()
            // Optional: connect to the broker as soon as the app opens.
            if (controller.mqttSettings.value.autoConnect && controller.mqtt.value.state == MqttState.DISCONNECTED) {
                controller.connectMqtt()
            }
        }

        setContent {
            val themeMode by controller.theme.collectAsState()
            val dark = isDark(themeMode)

            // Status-bar icons must contrast with the app's theme, not just the phone's.
            DisposableEffect(dark) {
                enableEdgeToEdge(
                    statusBarStyle = if (dark) SystemBarStyle.dark(AndroidColor.TRANSPARENT)
                    else SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT),
                    navigationBarStyle = if (dark) SystemBarStyle.dark(AndroidColor.TRANSPARENT)
                    else SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT),
                )
                onDispose {}
            }

            LedivaTheme(dark = dark) {
                var granted by remember { mutableStateOf(hasPermissions()) }
                var btOn by remember { mutableStateOf(controller.isBluetoothOn) }
                var showSettings by remember { mutableStateOf(false) }
                var unrestricted by remember { mutableStateOf(isUnrestricted()) }

                val batteryLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.StartActivityForResult()
                ) { unrestricted = isUnrestricted() }

                val permissionLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestMultiplePermissions()
                ) { _ ->
                    granted = hasPermissions()
                    if (granted) controller.resumeIfWanted()
                }

                val enableBtLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.StartActivityForResult()
                ) { btOn = controller.isBluetoothOn }

                if (showSettings) {
                    BackHandler { showSettings = false }
                    SettingsScreen(controller = controller, onClose = { showSettings = false })
                } else {
                    MainScreen(
                        controller = controller,
                        granted = granted,
                        btOn = btOn,
                        onRequestPermissions = { permissionLauncher.launch(permissionsToAsk) },
                        unrestricted = unrestricted,
                        onAllowBackground = {
                            @SuppressLint("BatteryLife")
                            val intent = Intent(
                                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                Uri.parse("package:$packageName"),
                            )
                            batteryLauncher.launch(intent)
                        },
                        onEnableBluetooth = {
                            @SuppressLint("MissingPermission")
                            val intent = Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)
                            enableBtLauncher.launch(intent)
                        },
                        onRefreshBt = { btOn = controller.isBluetoothOn },
                        onOpenSettings = { showSettings = true },
                    )
                }
            }
        }
    }
}

@Composable
private fun MainScreen(
    controller: BoardController,
    granted: Boolean,
    btOn: Boolean,
    onRequestPermissions: () -> Unit,
    unrestricted: Boolean,
    onAllowBackground: () -> Unit,
    onEnableBluetooth: () -> Unit,
    onRefreshBt: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val boards by controller.boards.collectAsState()
    val found by controller.found.collectAsState()
    val scanning by controller.scanning.collectAsState()
    val autoConnect by controller.autoConnect.collectAsState()
    val log by controller.log.collectAsState()
    val mqtt by controller.mqtt.collectAsState()

    Scaffold(modifier = Modifier.fillMaxSize()) { inner ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = 16.dp, end = 16.dp,
                top = inner.calculateTopPadding() + 12.dp,
                bottom = inner.calculateBottomPadding() + 12.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("LEDiva Bridge", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                        Text("BLE ⇄ MQTT bridge · phone ${controller.phoneId}", style = MaterialTheme.typography.bodySmall)
                    }
                    TextButton(onClick = onOpenSettings) { Text("Settings") }
                }
            }

            // ---- setup banners
            if (!granted) {
                item {
                    Banner("Bluetooth permission is needed to find and connect to your boards.") {
                        Button(onClick = onRequestPermissions) { Text("Grant permission") }
                    }
                }
            } else if (!btOn) {
                item {
                    Banner("Bluetooth is off.") {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = onEnableBluetooth) { Text("Turn on") }
                            OutlinedButton(onClick = onRefreshBt) { Text("Check again") }
                        }
                    }
                }
            }

            if (granted && !unrestricted) {
                item {
                    Banner(
                        "To keep the bridge running with the screen off, let LEDiva Bridge run " +
                            "without battery restrictions. Otherwise Android may pause MQTT after a while."
                    ) {
                        Button(onClick = onAllowBackground) { Text("Allow") }
                    }
                }
            }

            val ready = granted && btOn

            // ---- MQTT
            item { MqttCard(mqtt, controller, onOpenSettings) }

            // ---- BLE controls
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        enabled = ready,
                        onClick = { if (scanning) controller.stopScan() else controller.startScan() },
                    ) { Text(if (scanning) "Stop scan" else "Scan") }
                    Button(
                        enabled = ready && boards.isNotEmpty(),
                        onClick = { if (autoConnect) controller.stopAutoConnect() else controller.startAutoConnect() },
                    ) { Text(if (autoConnect) "Disconnect boards" else "Connect boards") }
                }
            }

            // ---- scan results
            if (scanning || found.isNotEmpty()) {
                item { SectionTitle(if (scanning) "Nearby (scanning…)" else "Nearby") }
                if (found.isEmpty()) {
                    item { Text("No LEDiva boards seen yet.", style = MaterialTheme.typography.bodySmall) }
                }
                items(found, key = { "f-" + it.mac }) { f ->
                    val added = boards.any { it.mac == f.mac }
                    Card(Modifier.fillMaxWidth()) {
                        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("LEDiva-${f.id}", fontWeight = FontWeight.SemiBold)
                                Text("${f.mac}   ${f.rssi} dBm", style = MaterialTheme.typography.bodySmall)
                            }
                            if (added) Text("Added", style = MaterialTheme.typography.bodySmall)
                            else Button(onClick = { controller.addBoard(f) }) { Text("Add") }
                        }
                    }
                }
            }

            // ---- tests + my boards
            if (boards.isNotEmpty()) {
                item { TestAllCard(boards, mqtt.state == MqttState.CONNECTED, controller) }
            }
            item { SectionTitle("My boards (${boards.size}/${Uuids.MAX_BOARDS})") }
            if (boards.isEmpty()) {
                item { Text("Tap Scan, then Add your boards.", style = MaterialTheme.typography.bodySmall) }
            }
            items(boards, key = { "b-" + it.id }) { board ->
                BoardCard(board, mqtt.state == MqttState.CONNECTED, controller)
            }

            // ---- log
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    SectionTitle("Log", Modifier.weight(1f))
                    TextButton(onClick = { controller.clearLog() }) { Text("Clear") }
                }
            }
            items(log.take(150)) { line ->
                Text(
                    "${line.time}  ${line.boardId.padEnd(4)} ${line.direction} ${line.text}",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    color = when (line.direction) {
                        "!" -> MaterialTheme.colorScheme.error
                        "←" -> MaterialTheme.colorScheme.primary
                        "⇡", "⇣" -> MaterialTheme.colorScheme.tertiary
                        else -> MaterialTheme.colorScheme.onSurface
                    },
                )
            }
        }
    }
}

@Composable
private fun MqttCard(mqtt: MqttUi, controller: BoardController, onOpenSettings: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("MQTT", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                val (label, color) = when (mqtt.state) {
                    MqttState.CONNECTED -> "● Connected" to StatusColors.ok
                    MqttState.CONNECTING -> "● Connecting" to StatusColors.busy
                    MqttState.DISCONNECTED ->
                        if (mqtt.detail != null) "● Error" to StatusColors.bad else "● Disconnected" to StatusColors.off
                }
                Text(label, color = color, style = MaterialTheme.typography.labelMedium)
            }
            Text(mqtt.url, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
            mqtt.detail?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            Text(
                "Sent ${mqtt.sent} · Received ${mqtt.received}" +
                    (mqtt.echo.result?.let { "   Echo: $it" } ?: ""),
                style = MaterialTheme.typography.bodySmall,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (mqtt.state == MqttState.DISCONNECTED) {
                    SmallButton("Connect", true, Modifier.weight(1f)) { controller.connectMqtt() }
                } else {
                    SmallButton("Disconnect", true, Modifier.weight(1f)) { controller.disconnectMqtt() }
                }
                SmallButton(
                    if (mqtt.echo.running) "Testing…" else "Echo ×${BoardController.BURST_COUNT}",
                    mqtt.state == MqttState.CONNECTED && !mqtt.echo.running,
                    Modifier.weight(1f),
                ) { controller.runEcho() }
                SmallButton("Settings", true, Modifier.weight(1f), onOpenSettings)
            }
        }
    }
}

@Composable
private fun TestAllCard(boards: List<BoardUi>, mqttUp: Boolean, controller: BoardController) {
    val readyCount = boards.count { it.state == LinkState.READY }
    val enabled = readyCount > 0
    val n = BoardController.BURST_COUNT
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Test all connected boards ($readyCount ready)", fontWeight = FontWeight.SemiBold)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                SmallButton("All on", enabled, Modifier.weight(1f)) { controller.setLedAll(true) }
                SmallButton("All off", enabled, Modifier.weight(1f)) { controller.setLedAll(false) }
                SmallButton("Blink all", enabled, Modifier.weight(1f)) { controller.blinkAll() }
                SmallButton("Status", enabled, Modifier.weight(1f)) { controller.statusAll() }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                SmallButton("BLE ping", enabled, Modifier.weight(1f)) { controller.runPingAll(TestPath.BLE) }
                SmallButton("BLE ×$n", enabled, Modifier.weight(1f)) { controller.runPingAll(TestPath.BLE, n) }
                SmallButton("MQTT ping", enabled && mqttUp, Modifier.weight(1f)) { controller.runPingAll(TestPath.MQTT) }
                SmallButton("MQTT ×$n", enabled && mqttUp, Modifier.weight(1f)) { controller.runPingAll(TestPath.MQTT, n) }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "BLE = phone ⇄ board. MQTT = phone → broker → phone → board and back.",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { controller.resetStats() }) { Text("Reset") }
            }
        }
    }
}

@Composable
private fun BoardCard(board: BoardUi, mqttUp: Boolean, controller: BoardController) {
    var text by remember(board.id) { mutableStateOf("""{"cmd":"status"}""") }
    val isReady = board.state == LinkState.READY
    val n = BoardController.BURST_COUNT

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("LEDiva-${board.id}", fontWeight = FontWeight.SemiBold)
                    Text(board.mac, style = MaterialTheme.typography.bodySmall)
                }
                StateLabel(board.state)
            }

            // Test results
            val led = when (board.ledOn) { true -> "on"; false -> "off"; null -> "?" }
            Text("LED: $led", style = MaterialTheme.typography.bodySmall)
            TestLine("BLE", board.ble)
            TestLine("MQTT", board.mqtt)
            Text(
                "Last: ${board.lastMessage ?: "—"}",
                fontFamily = FontFamily.Monospace, fontSize = 12.sp, maxLines = 2,
            )

            // Controls
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                SmallButton("On", isReady, Modifier.weight(1f)) { controller.setLed(board.id, true) }
                SmallButton("Off", isReady, Modifier.weight(1f)) { controller.setLed(board.id, false) }
                SmallButton("Toggle", isReady, Modifier.weight(1f)) { controller.toggle(board.id) }
                SmallButton("Blink", isReady, Modifier.weight(1f)) { controller.blink(board.id) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                SmallButton("BLE ping", isReady && !board.ble.running, Modifier.weight(1f)) {
                    controller.runPing(board.id, TestPath.BLE)
                }
                SmallButton(if (board.ble.running) "…" else "BLE ×$n", isReady && !board.ble.running, Modifier.weight(1f)) {
                    controller.runPing(board.id, TestPath.BLE, n)
                }
                SmallButton("MQTT ping", isReady && mqttUp && !board.mqtt.running, Modifier.weight(1f)) {
                    controller.runPing(board.id, TestPath.MQTT)
                }
                SmallButton(if (board.mqtt.running) "…" else "MQTT ×$n", isReady && mqttUp && !board.mqtt.running, Modifier.weight(1f)) {
                    controller.runPing(board.id, TestPath.MQTT, n)
                }
            }

            // Free-form command
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                singleLine = true,
                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(enabled = isReady, onClick = { controller.send(board.id, text.trim()) }) { Text("Send") }
                OutlinedButton(enabled = isReady, onClick = { controller.status(board.id) }) { Text("Status") }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { controller.removeBoard(board.id) }) { Text("Remove") }
            }
        }
    }
}

@Composable
private fun TestLine(label: String, t: LinkTest) {
    val last = t.lastMs?.let { "$it ms" } ?: "—"
    val summary = t.result?.let { "   (×${BoardController.BURST_COUNT}: $it)" } ?: ""
    Text(
        "$label: $last   ok ${t.ok}/${t.sent}$summary",
        style = MaterialTheme.typography.bodySmall,
        fontWeight = if (t.running) FontWeight.SemiBold else FontWeight.Normal,
    )
}

@Composable
private fun StateLabel(state: LinkState) {
    val (label, color) = when (state) {
        LinkState.READY -> "● Ready" to StatusColors.ok
        LinkState.CONNECTING -> "● Connecting" to StatusColors.busy
        LinkState.DISCONNECTED -> "● Disconnected" to StatusColors.off
    }
    Text(label, color = color, style = MaterialTheme.typography.labelMedium)
}

@Composable
fun SmallButton(label: String, enabled: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp),
    ) { Text(label, fontSize = 12.sp, maxLines = 1) }
}

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(text, style = MaterialTheme.typography.titleMedium, modifier = modifier.padding(top = 6.dp))
}

@Composable
private fun Banner(message: String, actions: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(message)
            actions()
        }
    }
}
