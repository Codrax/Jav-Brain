package jav.brain.debugui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material3.Switch
import androidx.compose.ui.text.input.PasswordVisualTransformation
import jav.brain.BrainConfig
import jav.brain.LogLevel
import jav.brain.Supervisor
import jav.brain.Turn

private val Ok = Color(0xFF3DDC84)
private val Off = Color(0xFF7A8290)
private val Warn = Color(0xFFFFB300)
private val Bad = Color(0xFFFF5370)
private val Think = Color(0xFF82AAFF)

/** Realtime debug view of the brain. Desktop window + Android debug APK. */
@Composable
fun BrainDebugScreen(
    brain: Supervisor,
    modifier: Modifier = Modifier,
    /** Apply: the host saves the config and restarts the brain. Null = read-only. */
    onConfigChange: ((BrainConfig) -> Unit)? = null,
    /** What the "Processor" dropdown offers on this device (phone: auto / npu / cpu, PC: auto / gpu / cpu). */
    processors: List<String> = listOf("auto", "gpu", "cpu"),
    hostSettings: @Composable () -> Unit = {},
) {
    val state by brain.state.collectAsState()
    val turns by brain.turns.collectAsState()
    val live by brain.live.collectAsState()
    val devices by brain.devices.collectAsState()
    val log by brain.log.collectAsState()

    MaterialTheme(colorScheme = darkColorScheme()) {
        Surface(modifier.fillMaxSize()) {
            DebugTabs(
                dashboard = {
                    item {
                        Card(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(14.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    val c = when (state) { "idle" -> Ok; "thinking", "waiting" -> Think; else -> Warn }
                                    Box(Modifier.size(14.dp).clip(CircleShape).background(c))
                                    Spacer(Modifier.width(10.dp))
                                    Text(state.uppercase(), color = c, fontWeight = FontWeight.Bold, fontSize = 22.sp)
                                }
                                Spacer(Modifier.height(6.dp))
                                Kv("model", brain.llm.name + if (brain.llm.ready) "" else " (not ready)", if (brain.llm.ready) Color.Unspecified else Bad)
                                Kv("devices", devices.filter { it.connected }.joinToString { "${it.name} (${it.actions.size})" }.ifEmpty { "none (no proxy, or nothing connected)" })
                                Kv("knowledge", brain.knowledgeInfo)
                                Kv("session", brain.sessionId?.take(8) ?: "–")
                            }
                        }
                    }
                    item { LiveCard(live?.text) }
                    item { TypeBox { brain.input(it) } }
                    item { Text("Turns", style = MaterialTheme.typography.titleSmall) }
                    if (turns.isEmpty()) item { Text("Nothing heard yet.", color = Color.Gray, fontSize = 13.sp) }
                    items(turns.take(40), key = { it.id }) { TurnCard(it) }
                },
                settings = {
                    if (onConfigChange != null) item { ConfigCard(brain.config, processors, onConfigChange) }
                    item {
                        Card(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                val c = brain.config
                                Text("Configuration", style = MaterialTheme.typography.titleSmall)
                                Kv("model", if (c.model.kind == "local") "local · ${c.model.path} · ctx ${c.model.contextSize}" else "openai · ${c.model.name} @ ${c.model.url}")
                                Kv("api", "${c.listenHost}:${c.listenPort}")
                                Kv("proxy", c.capUrl.ifBlank { "off" })
                                Kv("VPU", "connects to ws://${c.listenHost}:${c.listenPort}/vpu")
                                Kv("output", c.outputUrl.ifBlank { "none yet (replies are text only)" })
                                Kv("realtime", if (c.speculative) "decide on live text, confirm with transcript" else "wait for transcript")
                                Kv("history", "${c.historyTurns} turns, new conversation after ${c.conversationGapMs / 60_000} min")
                            }
                        }
                    }
                    item { hostSettings() }
                    item { Text("Devices", style = MaterialTheme.typography.titleSmall) }
                    items(devices) { d ->
                        Column(Modifier.padding(vertical = 3.dp)) {
                            Text("${d.name} · ${d.platform ?: "?"} · ${if (d.connected) "online" else "offline"}", fontWeight = FontWeight.Medium, color = if (d.connected) Color.Unspecified else Off)
                            Text(d.actions.joinToString(" "), fontSize = 10.sp, color = Color.Gray, fontFamily = FontFamily.Monospace)
                        }
                    }
                },
                logs = {
                    items(log.asReversed().take(400)) { e ->
                        val color = when (e.level) { LogLevel.DEBUG -> Color.Gray; LogLevel.INFO -> Color.White; LogLevel.WARN -> Warn; LogLevel.ERROR -> Bad }
                        Text("${hms(e.time)}  ${e.message}", color = color, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                    }
                },
            )
        }
    }
}

@Composable
private fun LiveCard(text: String?) {
    val pulse by rememberInfiniteTransition().animateFloat(0.3f, 1f, infiniteRepeatable(tween(700), RepeatMode.Reverse))
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Color(0xFF1E2230))) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(10.dp).clip(CircleShape).background(if (text != null) Bad else Off).alpha(if (text != null) pulse else 1f))
            Spacer(Modifier.width(10.dp))
            Text(text ?: "listening…", fontSize = 16.sp, fontStyle = if (text == null) FontStyle.Italic else FontStyle.Normal,
                color = if (text == null) Color.Gray else Color.White)
        }
    }
}

@Composable
private fun TypeBox(send: (String) -> Unit) {
    var text by remember { mutableStateOf("") }
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(text, { text = it }, Modifier.weight(1f), label = { Text("type to Jav") }, singleLine = true)
        Spacer(Modifier.width(8.dp))
        Button(onClick = { if (text.isNotBlank()) { send(text); text = "" } }) { Text("Send") }
    }
}

@Composable
private fun TurnCard(t: Turn) {
    val color = when (t.status) { "done" -> Ok; "not for me" -> Off; "error" -> Bad; else -> Think }
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Color(0xFF23262E))) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("\"${t.input}\"", Modifier.weight(1f), fontWeight = FontWeight.Medium)
                Text(t.status, color = color, fontSize = 12.sp)
            }
            val d = t.decision
            ThinkingPanel(t)
            if (d != null && d.addressed) {
                if (d.say.isNotBlank()) Text("Jav: ${d.say}", color = Ok, fontSize = 14.sp)
                for (a in d.actions) Text("→ ${a.device}: ${a.action} ${a.args}", fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = Color.LightGray)
            }
            for (o in t.outcomes) Text("${if (o.ok) "✓" else "✗"} ${o.device} ${o.action}" + (o.error?.let { ": $it" } ?: ""), fontSize = 11.sp,
                color = if (o.ok) Color.Gray else Bad, fontFamily = FontFamily.Monospace)
            t.error?.let { Text(it, color = Bad, fontSize = 12.sp) }
            Text("${t.source} · prompt ${t.promptTokens} tok ${t.promptMs} ms · gen ${t.genTokens} tok ${t.genMs} ms · total ${t.totalMs} ms" +
                (if (t.rounds > 1) " · ${t.rounds} rounds" else "") + (t.cache?.let { " · cache $it" } ?: ""), fontSize = 10.sp, color = Color.Gray)
        }
    }
}

@Composable
private fun Kv(k: String, v: String, color: Color = Color.Unspecified) {
    Row {
        Text(k, Modifier.width(80.dp), fontSize = 12.sp, color = Color.Gray)
        Text(v, fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = color)
    }
}

private fun hms(t: Long): String {
    val d = t % 86_400_000
    fun p(n: Long) = n.toString().padStart(2, '0')
    return "${p(d / 3_600_000)}:${p(d / 60_000 % 60)}:${p(d / 1000 % 60)}.${(d % 1000).toString().padStart(3, '0')} UTC"
}

@Composable
private fun ConfigCard(c: BrainConfig, processors: List<String>, onApply: (BrainConfig) -> Unit) {
    var processor by remember(c) { mutableStateOf(c.model.processor) }
    var owner by remember(c) { mutableStateOf(c.ownerName) }
    var local by remember(c) { mutableStateOf(c.model.kind != "openai") }
    var path by remember(c) { mutableStateOf(c.model.path) }
    var url by remember(c) { mutableStateOf(c.model.url) }
    var name by remember(c) { mutableStateOf(c.model.name) }
    var key by remember(c) { mutableStateOf(c.model.apiKey) }
    var cap by remember(c) { mutableStateOf(c.capUrl) }
    var capPw by remember(c) { mutableStateOf(c.capPassword) }
    var capPin by remember(c) { mutableStateOf(c.capFingerprint) }
    var out by remember(c) { mutableStateOf(c.outputUrl) }
    var spec by remember(c) { mutableStateOf(c.speculative) }
    var engine by remember(c) { mutableStateOf(c.searchEngine) }
    var searchUrl by remember(c) { mutableStateOf(c.searchUrl) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Config (Apply restarts the brain)", style = MaterialTheme.typography.titleSmall)
            Field(owner, { owner = it }, "owner's name")
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(local, { local = it }); Spacer(Modifier.width(8.dp))
                Text(if (local) "model on this device (llama.cpp)" else "OpenAI-compatible server (Ollama, online…)", fontSize = 13.sp)
            }
            if (local) {
                Field(path, { path = it }, "GGUF file (relative to the models folder)")
                Dropdown("Processor", processor, processors, ::processorLabel) { processor = it }
            }
            else {
                Field(url, { url = it }, "server URL, e.g. http://192.168.1.10:11434/v1")
                Field(name, { name = it }, "model name")
                Field(key, { key = it }, "API key (empty for Ollama)", secret = true)
            }
            Field(cap, { cap = it }, "proxy URL, e.g. https://192.168.1.10:7720 (empty = no devices)")
            Field(capPw, { capPw = it }, "proxy password", secret = true)
            Field(capPin, { capPin = it }, "proxy certificate SHA-256 (empty = trust first seen)")
            Field(out, { out = it }, "output module URL (empty = none)")
            Dropdown("Web search", engine, listOf("duckduckgo", "wikipedia", "searxng", "custom", "off"), { it }) { engine = it }
            if (engine == "searxng" || engine == "custom")
                Field(searchUrl, { searchUrl = it }, if (engine == "searxng") "SearXNG address (https://…)" else "search URL with %s for the query")
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(spec, { spec = it }); Spacer(Modifier.width(8.dp)); Text("start deciding on live text", fontSize = 13.sp)
            }
            Button(onClick = {
                onApply(c.copy(
                    ownerName = owner.trim(),
                    model = c.model.copy(kind = if (local) "local" else "openai", processor = processor, path = path.trim(), url = url.trim(), name = name.trim(), apiKey = key.trim()),
                    capUrl = cap.trim(), capPassword = capPw, capFingerprint = capPin.trim(),
                    outputUrl = out.trim(), speculative = spec, searchEngine = engine, searchUrl = searchUrl.trim(),
                ))
            }) { Text("Apply") }
        }
    }
}

@Composable
private fun Field(v: String, set: (String) -> Unit, label: String, secret: Boolean = false) =
    OutlinedTextField(v, set, Modifier.fillMaxWidth(), label = { Text(label) }, singleLine = true,
        visualTransformation = if (secret) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None)

/** The turn's steps, collapsed to one line until tapped: reasoning, progress updates, actions and their results. */
@Composable
private fun ThinkingPanel(t: Turn) {
    val steps = t.steps.ifEmpty {
        t.decision?.takeIf { it.addressed && it.reasoning.isNotBlank() }?.let { d ->
            listOf(jav.brain.Step(1, d.reasoning, d.say, d.actions, t.outcomes, d.possible, d.then))
        } ?: emptyList()
    }
    if (steps.isEmpty()) return
    var open by remember(t.id) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp).clip(androidx.compose.foundation.shape.RoundedCornerShape(6.dp))
        .background(Color(0xFF1B1D23)).clickable { open = !open }.padding(horizontal = 8.dp, vertical = 5.dp)) {
        val working = t.status.startsWith("step") || t.status == "thinking" || t.status == "acting"
        Text((if (open) "▾ " else "▸ ") + "Thinking · ${steps.size} step${if (steps.size == 1) "" else "s"}" + if (working) " …" else "",
            fontSize = 12.sp, color = Color(0xFF9AA4B5))
        if (open) for (st in steps) {
            Spacer(Modifier.height(4.dp))
            Text("${st.n}. ${st.reasoning}" + if (!st.possible) "  (not possible)" else "", fontSize = 12.sp, color = Color.LightGray, fontStyle = FontStyle.Italic)
            if (st.say.isNotBlank()) Text("   " + (if (st.then == "continue") "update: " else "answer: ") + st.say, fontSize = 12.sp, color = Ok)
            for ((i, a) in st.actions.withIndex()) {
                val o = st.outcomes.getOrNull(i)
                Text("   → ${a.device}: ${a.action} ${a.args}" + when { o == null -> ""; o.ok -> "  ✓"; else -> "  ✗ ${o.error}" },
                    fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = if (o != null && !o.ok) Bad else Color.Gray)
            }
        }
    }
}

private fun processorLabel(p: String) = when (p) {
    "auto" -> "Auto (fastest available)"; "npu" -> "NPU"; "gpu" -> "GPU"; "cpu" -> "CPU"; else -> p
}

@Composable
private fun Dropdown(label: String, value: String, options: List<String>, text: (String) -> String, pick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.width(90.dp), fontSize = 13.sp, color = Color.Gray)
        Box {
            OutlinedButton(onClick = { open = true }) { Text(text(value) + "  ▾") }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                for (o in options) DropdownMenuItem(text = { Text(text(o)) }, onClick = { pick(o); open = false })
            }
        }
    }
}
