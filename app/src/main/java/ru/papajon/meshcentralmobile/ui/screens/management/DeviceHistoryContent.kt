package ru.papajon.meshcentralmobile.ui.screens.management

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DecimalStyle
import java.time.format.FormatStyle
import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.management.DeviceHistory
import ru.papajon.meshcentralmobile.management.HistorySection
import ru.papajon.meshcentralmobile.management.PowerHistoryWindow
import ru.papajon.meshcentralmobile.ui.theme.MeshTheme

/** Rebase the calendar locally. Changing the clock must not start another server read. */
@Composable
private fun historyClock(): ZonedDateTime {
    val context = LocalContext.current
    var clock by remember { mutableStateOf(ZonedDateTime.now()) }
    LifecycleResumeEffect(context) {
        clock = ZonedDateTime.now()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                clock = ZonedDateTime.now()
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_DATE_CHANGED)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        onPauseOrDispose { context.unregisterReceiver(receiver) }
    }
    return clock
}

@Composable
internal fun DeviceHistoryContent(history: DeviceHistory, modifier: Modifier) {
    val clock = historyClock()
    val locale = LocalConfiguration.current.locales[0]
    val dateTime = remember(locale, clock.zone) {
        DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT, FormatStyle.MEDIUM)
            .withLocale(locale).withDecimalStyle(DecimalStyle.of(locale)).withZone(clock.zone)
    }
    val timeline = history.power as? HistorySection.Records
    val now = remember(clock, timeline) { System.currentTimeMillis() }
    val recent = remember(now, timeline) {
        timeline?.let { PowerHistoryWindow.recentTransitions(it.items, now, it.receivedAtMillis) }.orEmpty()
    }
    val events = history.events as? HistorySection.Records
    LazyColumn(modifier.testTag(DeviceInspectorTestTags.ContentList),
        contentPadding = PaddingValues(MeshTheme.spacing.lg), verticalArrangement = Arrangement.spacedBy(MeshTheme.spacing.sm)) {
        if (timeline != null && timeline.items.isNotEmpty()) item {
            PowerHistoryChart(timeline.items, now, timeline.receivedAtMillis, clock.zone)
        }
        item { Text(stringResource(R.string.parity_events), style = MaterialTheme.typography.titleMedium) }
        item { HistoryStatus(history.events) }
        items(events?.items.orEmpty()) { event ->
            Column(verticalArrangement = Arrangement.spacedBy(MeshTheme.spacing.xs)) {
                Text(event.timeMillis?.let { dateTime.format(Instant.ofEpochMilli(it)) } ?: stringResource(R.string.parity_unknown),
                    style = MaterialTheme.typography.labelMedium)
                Text(event.message ?: event.action ?: stringResource(R.string.parity_unknown))
                HorizontalDivider()
            }
        }
        item { Text(stringResource(R.string.parity_power_history), style = MaterialTheme.typography.titleMedium) }
        item { HistoryStatus(history.power) }
        items(recent) { transition ->
            Column {
                Text(dateTime.format(Instant.ofEpochMilli(transition.timeMillis)), style = MaterialTheme.typography.labelMedium)
                Text("${powerLabel(transition.previous)} → ${powerLabel(transition.current)}")
                HorizontalDivider()
            }
        }
    }
}

@Composable
private fun HistoryStatus(section: HistorySection<*>) {
    val message = when (section) {
        HistorySection.Loading -> R.string.manage_loading
        HistorySection.NoReply -> R.string.runtime_error_timeout
        HistorySection.Rejected -> R.string.history_rejected
        HistorySection.Failed -> R.string.parity_history_error
        is HistorySection.Records -> if (section.items.isEmpty()) R.string.parity_history_empty else return
    }
    val isError = section == HistorySection.Failed || section == HistorySection.Rejected || section == HistorySection.NoReply
    Text(stringResource(message), color = if (isError) MaterialTheme.colorScheme.error else LocalContentColor.current)
}

@Composable
internal fun powerLabel(power: Int?): String = when (power) {
    1 -> stringResource(R.string.parity_power_on)
    2, 3, 4 -> stringResource(R.string.manage_action_sleep) + " (S${power - 1})"
    5 -> stringResource(R.string.parity_hibernating)
    6, 8 -> stringResource(R.string.parity_power_off)
    else -> stringResource(R.string.parity_unknown)
}
