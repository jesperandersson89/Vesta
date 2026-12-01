package io.github.jesperandersson89.vestatodo.ui

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import io.github.jesperandersson89.vestatodo.data.JoinRequest
import io.github.jesperandersson89.vestatodo.data.ListDetail
import io.github.jesperandersson89.vestatodo.data.Member
import io.github.jesperandersson89.vestatodo.data.Todo

class ListActions(
    val onBack: () -> Unit,
    val onAdd: (String) -> Unit,
    val onToggle: (Todo, Boolean) -> Unit,
    val onRemove: (Todo) -> Unit,
    val onRetry: () -> Unit,
    val onLeave: () -> Unit,
    val inviteCode: () -> String,
    val onApprove: (JoinRequest) -> Unit,
    val onDecline: (JoinRequest) -> Unit,
    val onAddMember: (String) -> Unit,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ListScreen(detail: ListDetail, snackbar: SnackbarHostState, actions: ListActions) {
    var showPeople: Boolean by remember { mutableStateOf(false) }
    var newItem: String by remember { mutableStateOf("") }
    val badge: String = if (detail.requests.isNotEmpty()) " (${detail.requests.size})" else ""

    Scaffold(
        modifier = Modifier.imePadding(),
        topBar = {
            TopAppBar(
                title = { Text(detail.entry.title) },
                navigationIcon = { IconButton(onClick = actions.onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") } },
                actions = {
                    TextButton(onClick = { showPeople = true }) {
                        Icon(Icons.Default.Person, contentDescription = null)
                        Text(" People$badge")
                    }
                },
            )
        },
        bottomBar = {
            if (!detail.accessDenied) {
                Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = newItem,
                        onValueChange = { newItem = it },
                        placeholder = { Text("Add an item") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = {
                            actions.onAdd(newItem)
                            newItem = ""
                        }),
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(enabled = newItem.isNotBlank(), onClick = { actions.onAdd(newItem); newItem = "" }) {
                        Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Add")
                    }
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding: PaddingValues ->
        if (detail.accessDenied) {
            Column(Modifier.fillMaxSize().padding(padding).padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("No access yet", style = MaterialTheme.typography.titleLarge)
                Text("The relay has not let you into this list. The owner has to approve your request first.")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = actions.onRetry) { Text("Check again") }
                    TextButton(onClick = actions.onLeave) { Text("Remove from my lists") }
                }
            }
        } else {
            LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(horizontal = 8.dp)) {
                if (detail.items.isEmpty()) {
                    item { Text("Nothing here yet. Add the first item below.", modifier = Modifier.padding(16.dp)) }
                }
                items(detail.items, key = { it.id }) { todo: Todo ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = todo.done, onCheckedChange = { actions.onToggle(todo, it) })
                        Text(
                            todo.title,
                            modifier = Modifier.weight(1f),
                            textDecoration = if (todo.done) TextDecoration.LineThrough else null,
                            color = if (todo.done) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.onSurface,
                        )
                        IconButton(onClick = { actions.onRemove(todo) }) { Icon(Icons.Default.Delete, contentDescription = "Delete") }
                    }
                }
            }
        }
    }

    if (showPeople) PeopleDialog(detail, actions, onDismiss = { showPeople = false })
}

@Composable
private fun PeopleDialog(detail: ListDetail, actions: ListActions, onDismiss: () -> Unit) {
    val context: Context = LocalContext.current
    var memberId: String by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("People in this list") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                detail.members.forEach { member: Member -> Text("• ${member.name}") }
                if (detail.members.isEmpty()) Text("Loading…")

                if (detail.isOwner) {
                    HorizontalDivider()
                    Text("Invite someone", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "Send them the invite code. When they paste it, their request shows up here and you approve it.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { context.copyToClipboard("Invite code", actions.inviteCode()) }) { Text("Copy code") }
                        TextButton(onClick = { context.shareText("Join my list \"${detail.entry.title}\"", actions.inviteCode()) }) { Text("Share…") }
                    }

                    if (detail.requests.isNotEmpty()) {
                        HorizontalDivider()
                        Text("Waiting for your approval", style = MaterialTheme.typography.titleSmall)
                        detail.requests.forEach { request: JoinRequest ->
                            Card(Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(12.dp)) {
                                    Text(request.requesterName, style = MaterialTheme.typography.titleSmall)
                                    Text(request.requesterId, style = MaterialTheme.typography.bodySmall)
                                    Row {
                                        TextButton(onClick = { actions.onApprove(request) }) { Text("Approve") }
                                        TextButton(onClick = { actions.onDecline(request) }) { Text("Decline") }
                                    }
                                }
                            }
                        }
                    }

                    HorizontalDivider()
                    Text("Add by member id", style = MaterialTheme.typography.titleSmall)
                    OutlinedTextField(
                        value = memberId,
                        onValueChange = { memberId = it },
                        label = { Text("Member id") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    TextButton(enabled = memberId.isNotBlank(), onClick = { actions.onAddMember(memberId); memberId = "" }) { Text("Add") }
                } else {
                    HorizontalDivider()
                    TextButton(onClick = { onDismiss(); actions.onLeave() }) { Text("Remove from my lists") }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
    )
}

private fun Context.shareText(subject: String, text: String) {
    val send: Intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, subject)
        putExtra(Intent.EXTRA_TEXT, text)
    }
    startActivity(Intent.createChooser(send, "Share invite code"))
}
