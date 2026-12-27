package com.example.ja

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** Open from the existing player diagnostics overlay. */
@Composable
internal fun JaHandoffInspectorPanel(inspector: JaHandoffInspector) {
    var open by remember(inspector) { mutableStateOf(false) }
    TvFocusButton(onClick = { open = true }) { Text("Inspect handoff") }
    if (open) {
        val report by inspector.report.collectAsState()
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text("Handoff inspector") },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Exo first frame: ${if (report.firstFrame) "Yes" else "Not observed"}")
                    Text("HTTP failures: ${report.httpFailures}")
                    Text("Playlist entries: ${report.playlistEntries} · Network responses: ${report.networkResponses}")
                    Text("Gecko buffer appends: ${report.bufferAppends}")
                    Text("Snapshot match: ${report.snapshotMatch}")
                    Text("Gecko path comparison: ${report.routeComparison}")
                    Text("Playlist check: ${report.snapshotResult}")
                    Text("Gecko manifest: ${report.manifestStructure}")
                    Text("Executor manifest: ${report.executorManifestStructure}")
                    Text(inspector.finding(report))
                    Text("Recent events")
                    if (report.events.isEmpty()) Text("No events captured yet.")
                    report.events.asReversed().forEach { event ->
                        Text("+${event.atMs / 1000}s  ${event.source} · ${event.detail}")
                    }
                    Text("Missing observations do not establish the cause of a failure.")
                }
            },
            confirmButton = { TextButton(onClick = { open = false }) { Text("Close") } }
        )
    }
}
