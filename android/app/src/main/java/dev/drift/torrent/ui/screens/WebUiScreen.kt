package dev.drift.torrent.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.drift.torrent.engine.DriftEngineRepository
import dev.drift.torrent.ui.components.QrCodeCanvas
import dev.drift.torrent.ui.viewmodel.DriftViewModel

@Composable
fun WebUiScreen(viewModel: DriftViewModel) {
    val context = LocalContext.current
    val state by viewModel.uiState.collectAsState()
    val status = state.webUiStatus
    val settings = state.settings

    var portText by remember(settings.webUiPort) { mutableStateOf(settings.webUiPort.toString()) }
    var username by remember(settings.webUiUsername) { mutableStateOf(settings.webUiUsername) }
    var password by remember { mutableStateOf("") }

    val lanIp = remember { DriftEngineRepository.localIpv4Address() ?: "127.0.0.1" }
    val url = "http://$lanIp:${if (status.running) status.port else (portText.toIntOrNull() ?: 8080)}"

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Spacer(Modifier.height(8.dp))
        Text("Remote WebUI", style = MaterialTheme.typography.headlineMedium)

        Surface(shape = RoundedCornerShape(22.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(18.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        if (status.running) "Active on LAN" else "Disabled",
                        style = MaterialTheme.typography.titleMedium,
                        color = if (status.running) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        if (status.running) url else "Off by default for security",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = status.running,
                    onCheckedChange = { enable ->
                        viewModel.configureWebUi(
                            enabled = enable,
                            port = portText.toIntOrNull() ?: 8080,
                            username = username.trim().ifBlank { "admin" },
                            rawPassword = password.ifBlank { null }
                        )
                        if (enable && password.isNotBlank()) password = ""
                    }
                )
            }
        }

        if (status.running) {
            Surface(shape = RoundedCornerShape(22.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text("Scan from phone or laptop on the same Wi-Fi", style = MaterialTheme.typography.bodyMedium)
                    QrCodeCanvas(content = url, size = 190.dp)
                    Text(url, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                    OutlinedButton(onClick = {
                        val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cb.setPrimaryClip(ClipData.newPlainText("webui_url", url))
                        viewModel.notifyMessage("WebUI URL copied")
                    }) {
                        Icon(Icons.Rounded.ContentCopy, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text("Copy URL")
                    }
                }
            }
        }

        Surface(shape = RoundedCornerShape(22.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
            Column(modifier = Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Credentials & Port", style = MaterialTheme.typography.titleMedium)
                OutlinedTextField(
                    value = portText,
                    onValueChange = { portText = it.filter { ch -> ch.isDigit() } },
                    label = { Text("Port (e.g. 8080)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = username,
                    onValueChange = { username = it },
                    label = { Text("Username") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text(if (settings.webUiPasswordHash.isBlank()) "Password (required)" else "New password (leave blank to keep)") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Button(
                    onClick = {
                        viewModel.configureWebUi(
                            enabled = true,
                            port = portText.toIntOrNull() ?: 8080,
                            username = username.trim().ifBlank { "admin" },
                            rawPassword = password.ifBlank { null }
                        )
                        password = ""
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (status.running) "Apply & Restart WebUI" else "Save & Start WebUI")
                }
            }
        }

        Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
            Row(modifier = Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.Top) {
                Icon(Icons.Rounded.Security, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(10.dp))
                Text(
                    "Hardened Rust HTTP server: PBKDF2-HMAC-SHA256 salted password hashing (100k iterations), HttpOnly SameSite=Strict session cookies, brute-force lockout (5 failures → 5 min HTTP 429), and zero external CDNs.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Spacer(Modifier.height(80.dp))
    }
}
