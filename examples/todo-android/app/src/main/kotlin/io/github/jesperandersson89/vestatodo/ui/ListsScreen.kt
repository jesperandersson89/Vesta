package io.github.jesperandersson89.vestatodo.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.jesperandersson89.vesta.ConnectionState
import io.github.jesperandersson89.vestatodo.data.Invitation
import io.github.jesperandersson89.vestatodo.data.ListEntry
import io.github.jesperandersson89.vestatodo.data.ListStatus
import io.github.jesperandersson89.vestatodo.data.Session
import io.github.jesperandersson89.vestatodo.data.TodoUiState

fun Context.copyToClipboard(label: String, text: String) {
    (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText(label, text))
}

fun Context.clipboardText(): String? =
    (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ListsScreen(
    state: TodoUiState,
    snackbar: SnackbarHostState,
    onOpen: (String) -> Unit,
    onCreate: (String) -> Unit,
    onJoin: (String) -> Unit,
    onAccept: (Invitation) -> Unit,
    onDismiss: (Invitation) -> Unit,
    onSignOut: () -> Unit,
) {
    var showCreate: Boolean by remember { mutableStateOf(false) }
    var showJoin: Boolean by remember { mutableStateOf(false) }
    var showAccount: Boolean by remember { mutableStateOf(false) }
    val session: Session = state.session ?: return

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("My lists")
                        Text(connectionText(state.connection), style = MaterialTheme.typography.labelSmall)
                    }
                },
                actions = {
                    IconButton(onClick = { showAccount = true }) { Icon(Icons.Default.Person, contentDescription = "Account") }
                },
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { showCreate = true },
                icon = { Icon(Icons.Default.Add, contentDescription = null) },
                text = { Text("New list") },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding: PaddingValues ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item {
                OutlinedButton(onClick = { showJoin = true }, modifier = Modifier.fillMaxWidth()) { Text("Join a list with an invite code") }
            }
            items(state.invitations, key = { "invite-${it.listId}" }) { invitation: Invitation ->
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
                    Column(Modifier.padding(16.dp)) {
                        Text("You were added to \"${invitation.title}\"", style = MaterialTheme.typography.titleMedium)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = { onAccept(invitation) }) { Text("Accept") }
                            TextButton(onClick = { onDismiss(invitation) }) { Text("Ignore") }
                        }
                    }
                }
            }
            if (state.lists.isEmpty() && state.invitations.isEmpty()) {
                item {
                    Text(
                        "No lists yet. Create one, or ask someone for an invite code.",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(vertical = 24.dp),
                    )
                }
            }
            items(state.lists, key = { it.id }) { list: ListEntry ->
                val pending: Boolean = list.status == ListStatus.PENDING
                Card(modifier = Modifier.fillMaxWidth().clickable(enabled = !pending) { onOpen(list.id) }) {
                    Column(Modifier.padding(16.dp)) {
                        Text(list.title, style = MaterialTheme.typography.titleMedium)
                        val details: String = if (pending) "Waiting for the owner to approve" else {
                            val detail = state.details[list.id]
                            val open: Int = detail?.items?.count { !it.done } ?: 0
                            val who: String = if (list.ownerId == session.clientId) "Yours" else "Shared with you"
                            "$who · $open open"
                        }
                        Text(details, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }

    if (showCreate) {
        TextInputDialog(
            title = "New list",
            label = "Name",
            confirm = "Create",
            onDismiss = { showCreate = false },
            onConfirm = { onCreate(it); showCreate = false },
        )
    }
    if (showJoin) JoinDialog(onDismiss = { showJoin = false }, onJoin = { onJoin(it); showJoin = false })
    if (showAccount) AccountDialog(session = session, onDismiss = { showAccount = false }, onSignOut = { showAccount = false; onSignOut() })
}

private fun connectionText(state: ConnectionState): String = when (state) {
    ConnectionState.CONNECTED -> "Online"
    ConnectionState.CONNECTING -> "Connecting…"
    ConnectionState.DISCONNECTED -> "Offline, changes sync when you reconnect"
}

@Composable
fun TextInputDialog(title: String, label: String, confirm: String, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var text: String by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { OutlinedTextField(value = text, onValueChange = { text = it }, label = { Text(label) }, singleLine = true) },
        confirmButton = { TextButton(enabled = text.isNotBlank(), onClick = { onConfirm(text) }) { Text(confirm) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun JoinDialog(onDismiss: () -> Unit, onJoin: (String) -> Unit) {
    val context: Context = LocalContext.current
    var code: String by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Join a list") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Paste the invite code the owner sent you. Your member id is sent to them automatically; once they approve, the list shows up here.")
                OutlinedTextField(value = code, onValueChange = { code = it }, label = { Text("Invite code") }, minLines = 2, maxLines = 4)
                TextButton(onClick = { context.clipboardText()?.let { code = it } }) { Text("Paste from clipboard") }
            }
        },
        confirmButton = { TextButton(enabled = code.isNotBlank(), onClick = { onJoin(code) }) { Text("Ask to join") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun AccountDialog(session: Session, onDismiss: () -> Unit, onSignOut: () -> Unit) {
    val context: Context = LocalContext.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(session.username) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Your member id", style = MaterialTheme.typography.labelMedium)
                SelectionContainer { Text(session.clientId, style = MaterialTheme.typography.bodyLarge) }
                Text(
                    "Share it with a list owner if they want to add you directly. It is not a secret.",
                    style = MaterialTheme.typography.bodySmall,
                )
                TextButton(onClick = { context.copyToClipboard("Member id", session.clientId) }) { Text("Copy member id") }
                Text("Relay: ${session.relayUrl}", style = MaterialTheme.typography.bodySmall)
                Text(
                    "Signing out removes this device's copy of your lists. Sign in again with your username and password to get them back.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = { TextButton(onClick = onSignOut) { Text("Sign out") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}
