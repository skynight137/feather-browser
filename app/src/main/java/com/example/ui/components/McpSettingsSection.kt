package com.example.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.mcp.McpRegistry
import com.example.mcp.McpService
import com.example.mcp.McpSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/**
 * Settings > MCP server. Default OFF; token pairing, separate opt-ins for
 * evaluate_js and cookies, per-profile scope, audit log.
 */
@Composable
fun McpSettingsSection() {
    val context = LocalContext.current
    LaunchedEffect(Unit) { McpSettings.init(context) }
    // Audit entries arrive per MCP request; if they were part of this
    // state, every request recomposed the whole (very tall) section and
    // scrolling through it stuck. The audit list collects separately in
    // McpAuditLog below; this state only changes on real settings edits.
    val state by remember {
        McpSettings.state
            .map { it.copy(audit = emptyList()) }
            .distinctUntilChanged()
    }.collectAsState(initial = McpSettings.State())
    var token by remember { mutableStateOf<String?>(null) }
    var showQr by remember { mutableStateOf(false) }
    // The persistent notification is the visible "remotely controllable"
    // signal; ask for permission when enabling so it actually shows.
    val notificationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }
    // Profiles as their own flow: no recompute keyed on settings state.
    val profilesFlow = remember { McpRegistry.viewModel()?.profiles }
    val profiles by (profilesFlow?.collectAsState(initial = emptyList())
        ?: remember { mutableStateOf(emptyList()) })
    // Endpoint (network-interface enumeration) off the main thread, once
    // per enable/running change — never during composition/scroll.
    var endpoint by remember { mutableStateOf("http://<device-ip>:${McpSettings.PORT}${McpSettings.PATH}") }
    LaunchedEffect(state.enabled, state.running) {
        endpoint = withContext(Dispatchers.IO) { McpSettings.endpointDisplay() }
    }
    // Token load/generate in an effect, not a state write in composition.
    LaunchedEffect(state.enabled) {
        if (state.enabled && token == null) {
            token = withContext(Dispatchers.IO) { McpSettings.token() }
        }
    }

    fun copy(label: String, value: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, value))
        Toast.makeText(context, "$label copied", Toast.LENGTH_SHORT).show()
    }

    Column {
        Text(
            "Let an MCP client (Claude Code, etc.) drive this browser over your LAN/Tailscale. " +
                "Off by default; while on, a persistent notification shows and every request needs the pairing token.",
            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(6.dp))
        Text(
            "Threat model: token holder = session holder. Anyone with the token can read pages and " +
                "drive tabs in scoped profiles; with the opt-ins below they can also run JavaScript and " +
                "read/write cookies (login sessions). Never port-forward this to the public internet.",
            fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.error
        )

        ToggleRow(
            title = "MCP server",
            subtitle = if (state.running) "Running at $endpoint"
            else "Stopped — no listener. Port ${McpSettings.PORT}${McpSettings.PATH}",
            checked = state.enabled,
            onChange = { enabled ->
                McpSettings.setEnabled(enabled)
                if (enabled) {
                    if (android.os.Build.VERSION.SDK_INT >= 33) {
                        notificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                    }
                    // token loads via LaunchedEffect(state.enabled)
                    McpService.start(context)
                } else {
                    McpService.stop(context)
                }
            }
        )

        if (state.enabled) {
            val currentToken = token ?: "…"
            Spacer(Modifier.height(8.dp))
            Text("Endpoint", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Text(endpoint, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
            Spacer(Modifier.height(6.dp))
            Text("Pairing token", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Text(currentToken, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
            Spacer(Modifier.height(6.dp))
            Row {
                Button(onClick = { copy("MCP token", currentToken) }) { Text("Copy token") }
                Spacer(Modifier.width(8.dp))
                OutlinedButton(onClick = {
                    copy("MCP config", McpSettings.clientConfigSnippet().replace("<TOKEN>", currentToken))
                }) { Text("Copy client config") }
            }
            Spacer(Modifier.height(6.dp))
            Row {
                OutlinedButton(onClick = { showQr = !showQr }) {
                    Text(if (showQr) "Hide QR" else "Show QR")
                }
                Spacer(Modifier.width(8.dp))
                OutlinedButton(onClick = {
                    token = McpSettings.regenerateToken()
                    Toast.makeText(context, "Token regenerated — old token is dead", Toast.LENGTH_SHORT).show()
                }) { Text("Regenerate token") }
            }
            if (showQr) {
                val qrText = remember(currentToken, endpoint) {
                    "$endpoint#token=$currentToken"
                }
                val bitmap = remember(qrText) { QrCodeGenerator.generateBitmap(qrText, 512) }
                if (bitmap != null) {
                    Spacer(Modifier.height(8.dp))
                    Image(
                        bitmap = bitmap.asImageBitmap(),
                        contentDescription = "MCP pairing QR (endpoint + token)",
                        modifier = Modifier.size(180.dp)
                    )
                    Text(
                        "QR contains endpoint + token. Anyone who scans it controls this browser.",
                        fontSize = 11.sp, color = MaterialTheme.colorScheme.error
                    )
                }
            }

            HorizontalDivider(Modifier.height(16.dp))
            Text("Dangerous tools (separate opt-ins)", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            ToggleRow(
                title = "Allow evaluate_js",
                subtitle = "Arbitrary JavaScript in scoped tabs.",
                checked = state.allowEvaluateJs,
                onChange = { McpSettings.setAllowEvaluateJs(it) }
            )
            ToggleRow(
                title = "Allow cookie tools",
                subtitle = "get_cookies / set_cookies incl. HttpOnly values, per scoped profile.",
                checked = state.allowCookies,
                onChange = { McpSettings.setAllowCookies(it) }
            )
            ToggleRow(
                title = "Allow private tabs",
                subtitle = "Off = private tabs and the private profile are invisible to MCP.",
                checked = state.allowPrivateTabs,
                onChange = { McpSettings.setAllowPrivateTabs(it) }
            )

            HorizontalDivider(Modifier.height(16.dp))
            Text("Profile scope", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Text(
                "Unchecked profiles are invisible to MCP. Device-auth locked profiles stay locked.",
                fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            profiles.forEach { profile ->
                val inScope = if (profile.id == "private_session") state.allowPrivateTabs else (state.allowedProfileIds?.contains(profile.id) ?: true)
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Checkbox(
                        checked = inScope,
                        onCheckedChange = { checked ->
                            val current = state.allowedProfileIds
                                ?: profiles.map { it.id }.toSet()
                            val next = if (checked) current + profile.id else current - profile.id
                            McpSettings.setAllowedProfileIds(
                                if (next.containsAll(profiles.map { it.id })) null else next
                            )
                        }
                    )
                    Text("${profile.displayName} (${profile.id})", fontSize = 13.sp)
                }
            }

            HorizontalDivider(Modifier.height(16.dp))
            McpAuditLog()
        }
    }
}

/**
 * Audit entries collect here only, so per-request audit updates recompose
 * this small block instead of the whole MCP section. Capped and rendered
 * as one joined Text (one layout node, not 30).
 */
@Composable
private fun McpAuditLog() {
    val audit by remember {
        McpSettings.state.map { it.audit }.distinctUntilChanged()
    }.collectAsState(initial = emptyList())
    Text("Audit log (latest ${audit.size})", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    if (audit.isEmpty()) {
        Text("No MCP calls yet.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    } else {
        val joined = remember(audit) { audit.take(30).joinToString("\n") }
        Text(joined, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
    }
}

@Composable
private fun ToggleRow(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            Text(subtitle, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}
