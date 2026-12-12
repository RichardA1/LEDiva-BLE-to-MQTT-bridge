package com.modulardiva.ledivabridge

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun SettingsScreen(controller: BoardController, onClose: () -> Unit) {
    val saved by controller.mqttSettings.collectAsState()
    val theme by controller.theme.collectAsState()

    var useWss by remember { mutableStateOf(saved.useWss) }
    var host by remember { mutableStateOf(saved.host) }
    var port by remember { mutableStateOf(saved.port.toString()) }
    var path by remember { mutableStateOf(saved.path) }
    var username by remember { mutableStateOf(saved.username) }
    var password by remember { mutableStateOf("") }
    var autoConnect by remember { mutableStateOf(saved.autoConnect) }
    val hasPassword = remember { controller.settings.hasPassword() }

    val portNumber = port.toIntOrNull()
    val valid = host.isNotBlank() && portNumber != null && portNumber in 1..65535 && username.isNotBlank() &&
        (hasPassword || password.isNotEmpty())

    Scaffold(modifier = Modifier.fillMaxSize()) { inner ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(inner)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Settings", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)

            // ---- appearance (applies immediately)
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text("Appearance", fontWeight = FontWeight.SemiBold)
                    Choice("Follow phone setting", theme == ThemeMode.SYSTEM) { controller.setTheme(ThemeMode.SYSTEM) }
                    Choice("Light", theme == ThemeMode.LIGHT) { controller.setTheme(ThemeMode.LIGHT) }
                    Choice("Dark", theme == ThemeMode.DARK) { controller.setTheme(ThemeMode.DARK) }
                }
            }

            // ---- broker
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("MQTT broker", fontWeight = FontWeight.SemiBold)
                    Choice("Internet: secure WebSockets (Cloudflare)", useWss) {
                        useWss = true
                        if (port == "1883") port = "443"
                    }
                    Choice("LAN / Tailscale: plain MQTT", !useWss) {
                        useWss = false
                        if (port == "443") port = "1883"
                    }
                    OutlinedTextField(
                        value = host, onValueChange = { host = it.trim() },
                        label = { Text("Host") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                        supportingText = {
                            Text(if (useWss) "e.g. mqtt.example.com" else "server LAN IP, or its Tailscale IP")
                        },
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = port, onValueChange = { port = it.filter(Char::isDigit).take(5) },
                            label = { Text("Port") }, singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f),
                        )
                        if (useWss) {
                            OutlinedTextField(
                                value = path, onValueChange = { path = it.trim() },
                                label = { Text("Path") }, singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                    OutlinedTextField(
                        value = username, onValueChange = { username = it.trim() },
                        label = { Text("Username") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = password, onValueChange = { password = it },
                        label = { Text("Password") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        supportingText = {
                            Text(if (hasPassword) "Saved (encrypted). Leave blank to keep it." else "Stored encrypted on this phone.")
                        },
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Connect when the app opens", modifier = Modifier.weight(1f))
                        Switch(checked = autoConnect, onCheckedChange = { autoConnect = it })
                    }
                    Text(
                        "Client ID: lediva-bridge-${controller.phoneId}\n" +
                            "Keepalive 30 s · Last Will on lediva/bridge/${controller.phoneId}/status",
                        fontFamily = FontFamily.Monospace, fontSize = 11.sp,
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    enabled = valid,
                    onClick = {
                        controller.saveMqttSettings(
                            MqttSettings(
                                useWss = useWss,
                                host = host,
                                port = portNumber ?: saved.port,
                                path = path,
                                username = username,
                                autoConnect = autoConnect,
                            ),
                            password = password.ifEmpty { null },
                        )
                        onClose()
                    },
                ) { Text("Save") }
                OutlinedButton(onClick = onClose) { Text("Cancel") }
            }
        }
    }
}

@Composable
private fun Choice(label: String, selected: Boolean, onSelect: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .selectable(selected = selected, onClick = onSelect)
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Text(label, modifier = Modifier.padding(start = 8.dp))
    }
}
