package ru.papajon.meshcentralmobile.ui.screens.management

import android.icu.text.MeasureFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DecimalStyle
import java.time.format.FormatStyle
import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.management.PowerHistoryWindow
import ru.papajon.meshcentralmobile.management.PowerInterval
import ru.papajon.meshcentralmobile.management.PowerTransition
import ru.papajon.meshcentralmobile.ui.theme.MeshTheme

@Composable
internal fun PowerHistoryChart(
    transitions: List<PowerTransition>,
    nowMillis: Long,
    receivedAtMillis: Long = nowMillis,
    zone: ZoneId = ZoneId.systemDefault(),
) {
    val days = remember(nowMillis, zone) { PowerHistoryWindow.days(nowMillis, zone) }
    val rows = remember(transitions, days, receivedAtMillis, nowMillis) {
        val intervals = PowerHistoryWindow.intervals(transitions, nowMillis, zone, receivedAtMillis)
        days.map { PowerHistoryWindow.segments(it, intervals) }
    }
    val locale = LocalConfiguration.current.locales[0]
    val date = DateTimeFormatter.ofLocalizedDate(FormatStyle.SHORT).withLocale(locale).withDecimalStyle(DecimalStyle.of(locale)).withZone(zone)
    val updated = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT, FormatStyle.MEDIUM)
        .withLocale(locale).withDecimalStyle(DecimalStyle.of(locale)).withZone(zone).format(Instant.ofEpochMilli(receivedAtMillis))
    val percent = NumberFormat.getPercentInstance(locale).apply { maximumFractionDigits = 1 }
    val hours = remember(locale) { MeasureFormat.getInstance(locale, MeasureFormat.FormatWidth.SHORT) }
    val labels = (0..8).associateWith { powerLabel(it) }
    val unknown = stringResource(R.string.parity_unknown)
    val spacing = MeshTheme.spacing
    var selected by remember(days, zone, receivedAtMillis) { mutableStateOf<Int?>(null) }
    Column(Modifier.fillMaxWidth().testTag("parity2_history_chart"), verticalArrangement = Arrangement.spacedBy(spacing.sm)) {
        Text(stringResource(R.string.parity2_seven_days), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.integration_updated, updated), style = MaterialTheme.typography.labelMedium)
        Text(stringResource(R.string.parity2_history_note), style = MaterialTheme.typography.bodySmall)
        days.forEachIndexed { index, day ->
            val segments = rows[index]
            val duration = day.endMillis - day.startMillis
            val dayLabel = date.format(Instant.ofEpochMilli(day.startMillis)) +
                if (duration == PowerHistoryWindow.DAY) "" else " · " + hours.format(Measure(duration / 3600000.0, MeasureUnit.HOUR))
            val totals = segments.groupBy { labels[it.power] ?: unknown }.mapValues { (_, values) ->
                values.sumOf { it.endMillis - it.startMillis }
            }
            val summary = totals.entries.joinToString(" · ") { (label, time) ->
                "$label ${percent.format(time.toDouble() / duration)}"
            }
            Column(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("history_day_$index")
                .clickable(enabled = segments.isNotEmpty()) { selected = index }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(dayLabel, Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
                    if (segments.isNotEmpty()) Icon(Icons.AutoMirrored.Outlined.ArrowForward, null, Modifier.size(spacing.lg))
                }
                PowerBar(day, segments)
                Text(summary.ifEmpty { stringResource(R.string.parity_unknown) }, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    selected?.let { index ->
        PowerIntervals(date.format(Instant.ofEpochMilli(days[index].startMillis)), rows[index], zone, labels) { selected = null }
    }
}

@Composable
private fun PowerBar(day: PowerInterval, segments: List<PowerInterval>) {
    val colors = MaterialTheme.colorScheme
    val on = MeshTheme.colors.online
    val sleep = MeshTheme.colors.warning
    Canvas(Modifier.fillMaxWidth().height(MeshTheme.spacing.md)) {
        drawRect(colors.surfaceVariant)
        val duration = day.endMillis - day.startMillis
        fun x(time: Long) = ((time - day.startMillis).toDouble() / duration * size.width).toFloat()
        segments.forEach { segment ->
            val color = when (segment.power) {
                1 -> on
                2, 3, 4, 5 -> sleep
                6, 8 -> colors.outline
                else -> colors.secondaryContainer
            }
            drawRect(color, Offset(x(segment.startMillis), 0f), Size(x(segment.endMillis) - x(segment.startMillis), size.height))
        }
    }
}

@Composable
private fun PowerIntervals(
    date: String,
    segments: List<PowerInterval>,
    zone: ZoneId,
    labels: Map<Int, String>,
    close: () -> Unit,
) {
    val closeLabel = stringResource(R.string.common_action_close)
    val unknown = stringResource(R.string.parity_unknown)
    val locale = LocalConfiguration.current.locales[0]
    val time = DateTimeFormatter.ofPattern("HH:mm:ss xxx", locale).withZone(zone)
    val precise = DateTimeFormatter.ofPattern("HH:mm:ss.SSS xxx", locale).withZone(zone)
    fun format(instant: Instant) = (if (instant.nano == 0) time else precise).format(instant)
    val nextDate = DateTimeFormatter.ofLocalizedDate(FormatStyle.SHORT).withLocale(locale).withDecimalStyle(DecimalStyle.of(locale)).withZone(zone)
    AlertDialog(
        onDismissRequest = close,
        title = { Text(date) },
        text = {
            LazyColumn(Modifier.testTag("history_intervals"), verticalArrangement = Arrangement.spacedBy(MeshTheme.spacing.sm)) {
                items(segments) { segment ->
                    val start = Instant.ofEpochMilli(segment.startMillis)
                    val end = Instant.ofEpochMilli(segment.endMillis)
                    val endDate = if (end.atZone(zone).toLocalDate() != start.atZone(zone).toLocalDate()) {
                        nextDate.format(end) + " "
                    } else ""
                    Column {
                        Text(labels[segment.power] ?: unknown, style = MaterialTheme.typography.titleSmall)
                        Text("${format(start)} –\n$endDate${format(end)}",
                            style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Ltr))
                        HorizontalDivider(Modifier.padding(top = MeshTheme.spacing.sm))
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = close) { Text(closeLabel) } },
    )
}
