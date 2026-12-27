package dev.drift.torrent.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.drift.torrent.R
import dev.drift.torrent.platform.StorageHelper
import dev.drift.torrent.ui.viewmodel.DriftViewModel
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

private enum class LogLevelFilter(val label: String) {
    ALL("All"),
    INFO("Info"),
    WARN("Warn"),
    ERROR("Error")
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EventLogScreen(
    viewModel: DriftViewModel,
    onBack: () -> Unit
) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val logs by viewModel.transferLogs.collectAsStateWithLifecycle()
    var levelFilter by remember { mutableStateOf(LogLevelFilter.ALL) }
    var showConfirmClear by remember { mutableStateOf(false) }

    val timeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }
    val dateTimeFmt = remember { SimpleDateFormat("MMM d HH:mm:ss", Locale.US) }
    val todayDay = remember {
        Calendar.getInstance().let { "${it.get(Calendar.YEAR)}-${it.get(Calendar.DAY_OF_YEAR)}" }
    }

    val filteredLogs = remember(logs, levelFilter) {
        when (levelFilter) {
            LogLevelFilter.ALL -> logs
            LogLevelFilter.INFO -> logs.filter { it.level.uppercase(Locale.ROOT) !in setOf("WARN", "WARNING", "ERROR", "ERR") }
            LogLevelFilter.WARN -> logs.filter { it.level.uppercase(Locale.ROOT) in setOf("WARN", "WARNING") }
            LogLevelFilter.ERROR -> logs.filter { it.level.uppercase(Locale.ROOT) in setOf("ERROR", "ERR") }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Session Event Log") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.action_back))
                    }
                },
                actions = {
                    IconButton(
                        enabled = filteredLogs.isNotEmpty(),
                        onClick = {
                            val text = filteredLogs.joinToString("\n") { e ->
                                "${dateTimeFmt.format(Date(e.timestampEpochMs))} [${e.level.uppercase(Locale.ROOT)}] ${e.message}"
                            }
                            StorageHelper.copySensitiveToClipboard(context, "drift_logs", text)
                            viewModel.notifyMessage("Copied ${filteredLogs.size} log entries")
                        }
                    ) {
                        Icon(Icons.Rounded.ContentCopy, contentDescription = "Copy log")
                    }
                    IconButton(onClick = { showConfirmClear = true }, enabled = logs.isNotEmpty()) {
                        Icon(Icons.Rounded.DeleteOutline, contentDescription = "Clear logs")
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                LogLevelFilter.entries.forEach { filter ->
                    FilterChip(
                        selected = levelFilter == filter,
                        onClick = { levelFilter = filter },
                        label = { Text(filter.label) }
                    )
                }
            }

            if (filteredLogs.isEmpty()) {
                Column(
                    modifier = Modifier.fillMaxSize().padding(24.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        if (logs.isEmpty()) "No session events recorded yet." else "No events match the selected filter.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(filteredLogs, key = { it.id }) { entry ->
                        val badgeColor = when (entry.level.uppercase(Locale.ROOT)) {
                            "ERROR", "ERR" -> MaterialTheme.colorScheme.error
                            "WARN", "WARNING" -> MaterialTheme.colorScheme.tertiary
                            else -> MaterialTheme.colorScheme.primary
                        }
                        val cal = Calendar.getInstance().apply { timeInMillis = entry.timestampEpochMs }
                        val entryDay = "${cal.get(Calendar.YEAR)}-${cal.get(Calendar.DAY_OF_YEAR)}"
                        val ts = if (entryDay == todayDay) {
                            timeFmt.format(Date(entry.timestampEpochMs))
                        } else {
                            dateTimeFmt.format(Date(entry.timestampEpochMs))
                        }
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = entry.level.uppercase(Locale.ROOT),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = badgeColor
                                    )
                                    Text(
                                        text = ts,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        fontFamily = FontFamily.Monospace
                                    )
                                }
                                Text(entry.message, style = MaterialTheme.typography.bodySmall)
                                entry.infoHash?.let { hash ->
                                    Text(
                                        text = hash.take(16) + "…",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        fontFamily = FontFamily.Monospace
                                    )
                                }
                            }
                        }
                    }
                    item { Spacer(Modifier.height(24.dp)) }
                }
            }
        }
    }

    if (showConfirmClear) {
        AlertDialog(
            onDismissRequest = { showConfirmClear = false },
            title = { Text("Clear session logs?") },
            text = { Text("This permanently deletes all ${logs.size} recorded session log entries.") },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    onClick = {
                        viewModel.clearLogs()
                        showConfirmClear = false
                    }
                ) { Text("Clear") }
            },
            dismissButton = { TextButton(onClick = { showConfirmClear = false }) { Text("Cancel") } }
        )
    }
}
