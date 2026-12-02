package io.github.jesperandersson89.timecapsule.ui

import android.view.Window
import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.DisposableEffect
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.github.jesperandersson89.timecapsule.data.PendingSetup

@Composable
fun WelcomeScreen(
    busy: Boolean,
    error: String?,
    onStart: (name: String) -> Unit,
    onRestore: (phrase: String, name: String) -> Unit,
    onEdit: () -> Unit,
) {
    var restoring: Boolean by rememberSaveable { mutableStateOf(false) }
    var name: String by rememberSaveable { mutableStateOf("") }
    var phrase: String by rememberSaveable { mutableStateOf("") }

    Column(
        modifier = Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text("Time Capsule", style = MaterialTheme.typography.headlineLarge)
        Text(
            "Write a letter to your friends that nobody can open before its date: not you, not the server, not one " +
                "impatient friend. It opens when enough of you open the app on the day, even if this app, its maker " +
                "and its server are long gone.",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(top = 8.dp, bottom = 24.dp),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = !restoring, onClick = { restoring = false; onEdit() }, label = { Text("I'm new") })
            FilterChip(selected = restoring, onClick = { restoring = true; onEdit() }, label = { Text("I have a recovery phrase") })
        }
        Spacer(Modifier.height(16.dp))
        OutlinedTextField(
            value = name,
            onValueChange = { name = it; onEdit() },
            label = { Text("Your name") },
            supportingText = { Text("How your friends will see you.") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        if (restoring) {
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = phrase,
                onValueChange = { phrase = it; onEdit() },
                label = { Text("Recovery phrase (24 words)") },
                supportingText = { Text("This phone replaces any phone you used before.") },
                minLines = 3,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (error != null) Text(error, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 12.dp))
        Spacer(Modifier.height(16.dp))
        Button(
            enabled = !busy && name.isNotBlank() && (!restoring || phrase.isNotBlank()),
            onClick = { if (restoring) onRestore(phrase, name) else onStart(name) },
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (busy) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
                Text("Working…")
            } else {
                Text(if (restoring) "Restore" else "Continue")
            }
        }
    }
}

/** Shows the 24 words, then asks for three of them back before anything is published. */
@Composable
fun PhraseScreen(
    setup: PendingSetup,
    busy: Boolean,
    error: String?,
    onConfirm: (answers: List<String>) -> Unit,
    onBack: () -> Unit,
    onEdit: () -> Unit,
) {
    var checking: Boolean by remember(setup) { mutableStateOf(false) }
    val answers: SnapshotStateList<String> = remember(setup) { mutableStateListOf<String>().apply { repeat(setup.quiz.size) { add("") } } }
    val window: Window? = LocalActivity.current?.window
    DisposableEffect(window) {
        window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }

    Column(
        modifier = Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
    ) {
        Text("Your recovery phrase", style = MaterialTheme.typography.headlineSmall)
        if (!checking) {
            Text(
                "Write these 24 words on paper, in order, and keep them somewhere safe. They are the only way to get " +
                    "your capsules back on a new phone, in ten years too. This phone will not keep them.",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(vertical = 12.dp),
            )
            setup.words.chunked(3).forEachIndexed { row: Int, words: List<String> ->
                Row(Modifier.fillMaxWidth()) {
                    words.forEachIndexed { column: Int, word: String ->
                        Text(
                            "${row * 3 + column + 1}. $word",
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.weight(1f).padding(vertical = 4.dp),
                        )
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
            Button(onClick = { checking = true }, modifier = Modifier.fillMaxWidth()) { Text("I wrote them down") }
            TextButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) { Text("Cancel") }
        } else {
            Text(
                "Type these words from your paper to check it.",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(vertical = 12.dp),
            )
            setup.quiz.forEachIndexed { i: Int, position: Int ->
                OutlinedTextField(
                    value = answers[i],
                    onValueChange = { answers[i] = it; onEdit() },
                    label = { Text("Word ${position + 1}") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                )
            }
            if (error != null) Text(error, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(vertical = 8.dp))
            Button(
                enabled = !busy && answers.all { it.isNotBlank() },
                onClick = { onConfirm(answers.toList()) },
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (busy) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text("Setting up…")
                } else {
                    Text("Finish")
                }
            }
            OutlinedButton(onClick = { checking = false; onEdit() }, modifier = Modifier.fillMaxWidth()) { Text("Show the words again") }
        }
    }
}
