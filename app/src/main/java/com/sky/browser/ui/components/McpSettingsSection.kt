package com.sky.browser.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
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
import com.sky.browser.data.model.BrowserProfile
import com.sky.browser.mcp.McpRegistry
import com.sky.browser.mcp.McpService
import com.sky.browser.mcp.McpSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/**
 * Settings > MCP server, split across several LazyColumn items.
 *
 * Previously the whole section (intro + token + opt-ins + profile scope +
 * audit log) was ONE giant LazyColumn item. LazyColumn prefetches the next
 * item while the previous section is on screen, so composing/measuring that
 * multi-screen-tall card happened on the scroll path; worse, the audit log
 * lived inside the same item, so every MCP request invalidated the whole
 * card's measure. Now each block is its own item and the audit block is
 * fixed-height with a 10-line cap, so a request only remeasures that block.
 *
 * State is collected once in [rememberMcpSettingsHolder] (audit stripped,
 * so per-request audit emissions never recompose Settings); each item reads
 * only the snapshot state it renders.
 */
class McpSettingsHolder internal constructor(
    val context: Context,
    val state: State<McpSettings.State>,
    val profiles: State<List<BrowserProfile>>
) {
    var token by mutableStateOf<String?>(null)
    var showQr by mutableStateOf(false)
    var endpoint by mutableStateOf("http://<device-ip>:${McpSettings.PORT}${McpSettings.PATH}")
    var requestNotificationPermission: () -> Unit = {}

    fun copy(label: String, value: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, value))
        Toast.makeText(context, "$label copied", Toast.LENGTH_SHORT).show()
    }
}

@Composable
fun rememberMcpSettingsHolder(): McpSettingsHolder {
    val context = LocalContext.current
    LaunchedEffect(Unit) { McpSettings.init(context) }
    val state = remember {
        McpSettings.state.map { it.copy(audit = emptyList()) }.distinctUntilChanged()
    }.collectAsState(initial = McpSettings.State())
    val profilesFlow = remember { McpRegistry.viewModel()?.profiles }
    val profiles: State<List<BrowserProfile>> =
        profilesFlow?.collectAsState(initial = emptyList())
            ?: remember { mutableStateOf(emptyList()) }
    val holder = remember(context, state, profiles) {
        McpSettingsHolder(context, state, profiles)
    }
    val notificationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }
    holder.requestNotificationPermission = {
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            notificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    val enabled = state.value.enabled
    val running = state.value.running
    LaunchedEffect(enabled, running) {
        holder.endpoint = withContext(Dispatchers.IO) { McpSettings.endpointDisplay() }
    }
    LaunchedEffect(enabled) {
        if (enabled && holder.token == null) {
            holder.token = withContext(Dispatchers.IO) { McpSettings.token() }
        }
    }
    return holder
}

/** Emits the MCP blocks as separate LazyColumn items. [enabled] is read by the caller so item count tracks the toggle. */
fun LazyListScope.mcpSettingsItems(holder: McpSettingsHolder, enabled: Boolean) {
    item(key = "mcp_intro") { McpIntroCard(holder) }
    if (enabled) {
        item(key = "mcp_token") { McpTokenCard(holder) }
        item(key = "mcp_optins") { McpOptInsCard(holder) }
        item(key = "mcp_scope") { McpScopeCard(holder) }
        item(key = "mcp_audit") { McpAuditCard() }
    }
}

@Composable
private fun McpCard(title: String, content: @Composable () -> Unit) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            title,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.9.sp,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(start = 4.dp, bottom = 8.dp)
        )
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 2.dp,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.85f)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) { content() }
        }
    }
}

@Composable
private fun McpIntroCard(holder: McpSettingsHolder) {
    val state = holder.state.value
    McpCard("MCP SERVER") {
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
            subtitle = if (state.running) "Running at ${holder.endpoint}"
            else "Stopped — no listener. Port ${McpSettings.PORT}${McpSettings.PATH}",
            checked = state.enabled,
            onChange = { enabled ->
                McpSettings.setEnabled(enabled)
                if (enabled) {
                    holder.requestNotificationPermission()
                    McpService.start(holder.context)
                } else {
                    McpService.stop(holder.context)
                }
            }
        )
    }
}

@Composable
private fun McpTokenCard(holder: McpSettingsHolder) {
    val currentToken = holder.token ?: "…"
    McpCard("MCP PAIRING") {
        Text("Endpoint", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        Text(holder.endpoint, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
        Spacer(Modifier.height(6.dp))
        Text("Pairing token", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        Text(currentToken, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
        Spacer(Modifier.height(6.dp))
        Row {
            Button(onClick = { holder.copy("MCP token", currentToken) }) { Text("Copy token") }
            Spacer(Modifier.width(8.dp))
            OutlinedButton(onClick = {
                holder.copy("MCP config", McpSettings.clientConfigSnippet().replace("<TOKEN>", currentToken))
            }) { Text("Copy client config") }
        }
        Spacer(Modifier.height(6.dp))
        Row {
            OutlinedButton(onClick = { holder.showQr = !holder.showQr }) {
                Text(if (holder.showQr) "Hide QR" else "Show QR")
            }
            Spacer(Modifier.width(8.dp))
            OutlinedButton(onClick = {
                holder.token = McpSettings.regenerateToken()
                Toast.makeText(holder.context, "Token regenerated — old token is dead", Toast.LENGTH_SHORT).show()
            }) { Text("Regenerate token") }
        }
        if (holder.showQr) {
            val qrText = remember(currentToken, holder.endpoint) { "${holder.endpoint}#token=$currentToken" }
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
    }
}

@Composable
private fun McpOptInsCard(holder: McpSettingsHolder) {
    val state = holder.state.value
    McpCard("MCP DANGEROUS TOOLS") {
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
            title = "Keep run Foreground",
            subtitle = "Render the active page live in the MCP notification while backgrounded " +
                "(like an in-app browser preview). Screenshot uses the same render. " +
                "Off = MCP runs normally with no notification render. Uses more battery.",
            checked = state.keepRunForeground,
            onChange = {
                McpSettings.setKeepRunForeground(it)
                McpService.refresh(holder.context)
            }
        )
        ToggleRow(
            title = "Allow private tabs",
            subtitle = "Off = private tabs and the private profile are invisible to MCP.",
            checked = state.allowPrivateTabs,
            onChange = { McpSettings.setAllowPrivateTabs(it) }
        )
    }
}

@Composable
private fun McpScopeCard(holder: McpSettingsHolder) {
    val state = holder.state.value
    val profiles = holder.profiles.value
    McpCard("MCP PROFILE SCOPE") {
        Text(
            "Unchecked profiles are invisible to MCP. Device-auth locked profiles stay locked.",
            fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        profiles.forEach { profile ->
            val inScope = if (profile.id == "private_session") state.allowPrivateTabs
            else (state.allowedProfileIds?.contains(profile.id) ?: true)
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Checkbox(
                    checked = inScope,
                    onCheckedChange = { checked ->
                        val current = state.allowedProfileIds ?: profiles.map { it.id }.toSet()
                        val next = if (checked) current + profile.id else current - profile.id
                        McpSettings.setAllowedProfileIds(
                            if (next.containsAll(profiles.map { it.id })) null else next
                        )
                    }
                )
                Text("${profile.displayName} (${profile.id})", fontSize = 13.sp)
            }
        }
    }
}

/**
 * Audit log is NOT rendered in Settings (Xi: export file only, cheaper).
 * This card only offers SAF export + clear; no audit flow is collected
 * here, so MCP requests never recompose or remeasure Settings.
 */
@Composable
private fun McpAuditCard() {
    val context = LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val ok = withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openOutputStream(uri)?.use {
                            it.write(McpSettings.auditExportText().toByteArray(Charsets.UTF_8))
                        } ?: error("no output stream")
                    }.isSuccess
                }
                Toast.makeText(
                    context,
                    if (ok) "Audit log exported" else "Audit log export failed",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }
    McpCard("MCP AUDIT LOG") {
        Text(
            "Audit entries are stored on device only and not shown here. " +
                "Export them to a file when needed.",
            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(8.dp))
        Row {
            Button(onClick = { exportLauncher.launch("sky-mcp-audit.txt") }) {
                Text("Export audit log")
            }
            Spacer(Modifier.width(8.dp))
            OutlinedButton(onClick = {
                McpSettings.clearAudit()
                Toast.makeText(context, "Audit log cleared", Toast.LENGTH_SHORT).show()
            }) { Text("Clear") }
        }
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
