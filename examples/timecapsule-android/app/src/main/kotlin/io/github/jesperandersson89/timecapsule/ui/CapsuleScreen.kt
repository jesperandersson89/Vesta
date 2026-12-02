package io.github.jesperandersson89.timecapsule.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.jesperandersson89.timecapsule.data.CapsuleStatus
import io.github.jesperandersson89.timecapsule.data.CapsuleView
import io.github.jesperandersson89.timecapsule.data.Person
import java.time.Instant

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CapsuleScreen(capsule: CapsuleView?, me: Person, onBack: () -> Unit) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(capsule?.title ?: "Capsule") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") } },
            )
        },
    ) { padding: PaddingValues ->
        Column(Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
            if (capsule == null) {
                Text("Sending…")
                return@Column
            }
            val now: Instant = Instant.now()
            Text(if (capsule.author.groupId == me.groupId && capsule.authorKnown) "From you" else "From ${authorLabel(capsule)}", style = MaterialTheme.typography.titleMedium)
            Text(statusLine(capsule, now), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 4.dp))

            if (capsule.status == CapsuleStatus.OPEN && capsule.text != null) {
                Card(Modifier.padding(vertical = 16.dp)) {
                    SelectionContainer { Text(capsule.text, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(16.dp)) }
                }
                Text(
                    "Written by ${authorLabel(capsule)} on ${formatWrittenAt(capsule.writtenAt)}: the date the server received it, which nobody can backdate.",
                    style = MaterialTheme.typography.bodySmall,
                )
            } else {
                Text(
                    when {
                        capsule.recipients.size == 1 -> "Only you can open this one, on its date."
                        else -> "It opens when ${capsule.threshold} of the ${capsule.recipients.size} people below have opened the app on or after its date. " +
                            "Nobody can open it alone before then: your friends promise not to peek."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(vertical = 16.dp),
                )
            }

            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            Text("Opens ${formatDateTime(capsule.openAt)}", style = MaterialTheme.typography.bodyMedium)
            Text("For", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp))
            for (person: Person in capsule.recipients) {
                val name: String = if (person.groupId == me.groupId) "${person.name} (you)" else person.name
                val released: String = if (person.groupId in capsule.releasedBy) "  ✓ added their piece" else ""
                Text("• $name$released", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 4.dp))
            }
        }
    }
}
