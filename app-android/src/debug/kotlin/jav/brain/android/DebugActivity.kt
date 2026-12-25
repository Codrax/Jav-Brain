package jav.brain.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import jav.brain.debugui.BrainDebugScreen

/** Debug build only: realtime view of the brain running in [BrainService]. */
class DebugActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        Permissions.startService(this)
        setContent {
            val brain by BrainHolder.brain.collectAsState()
            val status by BrainHolder.status.collectAsState()
            val b = brain
            if (b != null) {
                BrainDebugScreen(
                    b,
                    processors = listOf("auto", "npu", "cpu"),
                    modifier = Modifier.safeDrawingPadding(),
                    onConfigChange = { BrainHolder.saveConfig(this, it); BrainHolder.restart(this) },
                    hostSettings = {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("Models folder: ${BrainHolder.modelDir(this@DebugActivity)}")
                            BrainHolder.link?.let { lk ->
                                val st by lk.engine.linkState.collectAsState()
                                Text("This Jav on the proxy (capability ai): " + if (st.connected) "linked" else "not linked" + (st.lastError?.let { " · $it" } ?: ""))
                                Text("Add to the proxy's cap.conf:")
                                androidx.compose.foundation.text.selection.SelectionContainer {
                                    Text(lk.pairing, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
                                }
                            }
                            OutlinedButton(onClick = { BrainService.stop(this@DebugActivity) }) { Text("Stop service") }
                        }
                    },
                )
            } else {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    Surface(Modifier.fillMaxSize()) {
                        Column(
                            Modifier.safeDrawingPadding().padding(24.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text(status)
                            if (status == "Not running") Button(onClick = { Permissions.startService(this@DebugActivity) }) { Text("Start") }
                        }
                    }
                }
            }
        }
    }
}
