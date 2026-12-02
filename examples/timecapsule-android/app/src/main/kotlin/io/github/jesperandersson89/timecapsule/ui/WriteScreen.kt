package io.github.jesperandersson89.timecapsule.ui

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.jesperandersson89.timecapsule.data.CapsuleProtocol
import io.github.jesperandersson89.timecapsule.data.CapsuleUiState
import io.github.jesperandersson89.timecapsule.data.Contact
import io.github.jesperandersson89.timecapsule.data.Draft
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun WriteScreen(state: CapsuleUiState, busy: Boolean, snackbar: SnackbarHostState, onSend: (Draft) -> Unit, onBack: () -> Unit) {
    val context: Context = LocalContext.current
    var title: String by rememberSaveable { mutableStateOf("") }
    var text: String by rememberSaveable { mutableStateOf("") }
    var openAtMillis: Long by rememberSaveable { mutableLongStateOf(ZonedDateTime.now().plusYears(10).truncatedTo(ChronoUnit.DAYS).toInstant().toEpochMilli()) }
    var includeMe: Boolean by rememberSaveable { mutableStateOf(true) }
    var chosen: Set<String> by remember { mutableStateOf(emptySet()) }
    val verified: List<Contact> = state.contacts.filter { it.verified == true }
    val count: Int = chosen.size + if (includeMe) 1 else 0
    var threshold: Int by remember { mutableIntStateOf(CapsuleProtocol.defaultThreshold(count)) }
    val minThreshold: Int = if (count <= 1) 1 else 2
    val clamped: Int = threshold.coerceIn(minThreshold, maxOf(minThreshold, count))
    val openAt: Instant = Instant.ofEpochMilli(openAtMillis)

    fun choose(set: Set<String>, me: Boolean) {
        chosen = set
        includeMe = me
        threshold = CapsuleProtocol.defaultThreshold(set.size + if (me) 1 else 0)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("New capsule") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") } },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding: PaddingValues ->
        Column(Modifier.padding(padding).fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(16.dp)) {
            OutlinedTextField(
                value = title,
                onValueChange = { title = it.take(CapsuleProtocol.MAX_TITLE) },
                label = { Text("Title") },
                supportingText = { Text("Recipients see it before the date, the server never does.") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = text,
                onValueChange = { text = it.take(CapsuleProtocol.MAX_TEXT) },
                label = { Text("Your letter") },
                minLines = 6,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            )

            Text("Opens", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 16.dp))
            Text("${formatDateTime(openAt)} (${formatUntil(openAt, Instant.now())})", style = MaterialTheme.typography.bodyMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AssistChip(onClick = { openAtMillis = Instant.now().plusSeconds(120).toEpochMilli() }, label = { Text("In 2 minutes (try it)") })
                AssistChip(onClick = { openAtMillis = startOfDay(LocalDate.now().plusYears(1)) }, label = { Text("In a year") })
                AssistChip(onClick = { openAtMillis = startOfDay(LocalDate.now().plusYears(10)) }, label = { Text("In 10 years") })
                AssistChip(onClick = { pickDateTime(context, openAt) { openAtMillis = it.toEpochMilli() } }, label = { Text("Pick a date…") })
            }

            Text("For", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 16.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = includeMe, onCheckedChange = { choose(chosen, it) })
                Text("Me (${state.me?.name}): keeps a copy and a piece of the key")
            }
            for (contact: Contact in verified) {
                val id: String = contact.person.groupId
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = id in chosen, onCheckedChange = { choose(if (it) chosen + id else chosen - id, includeMe) })
                    Text(contact.person.name)
                }
            }
            if (verified.isEmpty()) {
                Text("Add friends on the Friends tab to send them capsules.", style = MaterialTheme.typography.bodySmall)
            }

            if (count >= 2) {
                Text("Opening needs $clamped of $count", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 16.dp))
                if (count > 2) {
                    Slider(
                        value = clamped.toFloat(),
                        onValueChange = { threshold = it.roundToInt() },
                        valueRange = 2f..count.toFloat(),
                        steps = count - 3,
                    )
                }
                Text(
                    "It opens even if ${count - clamped} of you lose everything. Before the date nobody can open it alone; " +
                        "$clamped of you together with a modified app could, so choose friends who will not peek.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            Spacer(Modifier.height(16.dp))
            Button(
                enabled = !busy && count >= 1 && title.isNotBlank() && text.isNotBlank(),
                onClick = { onSend(Draft(title, text, openAt, chosen.toList(), includeMe, clamped)) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (busy) "Sealing…" else "Seal and send") }
            OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) { Text("Cancel") }
        }
    }
}

private fun startOfDay(date: LocalDate): Long = date.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

private fun pickDateTime(context: Context, current: Instant, onPicked: (Instant) -> Unit) {
    val zoned: ZonedDateTime = current.atZone(ZoneId.systemDefault())
    DatePickerDialog(context, { _, year: Int, month: Int, day: Int ->
        TimePickerDialog(context, { _, hour: Int, minute: Int ->
            onPicked(LocalDate.of(year, month + 1, day).atTime(LocalTime.of(hour, minute)).atZone(ZoneId.systemDefault()).toInstant())
        }, zoned.hour, zoned.minute, true).show()
    }, zoned.year, zoned.monthValue - 1, zoned.dayOfMonth).show()
}
