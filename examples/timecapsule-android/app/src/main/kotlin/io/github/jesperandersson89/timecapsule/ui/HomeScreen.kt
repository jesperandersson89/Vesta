package io.github.jesperandersson89.timecapsule.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Tab
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import io.github.jesperandersson89.timecapsule.data.CapsuleUiState
import io.github.jesperandersson89.timecapsule.data.CapsuleView
import io.github.jesperandersson89.timecapsule.data.Contact
import io.github.jesperandersson89.vesta.ConnectionState
import java.time.Instant

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    state: CapsuleUiState,
    friendsTab: Boolean,
    snackbar: SnackbarHostState,
    onTab: (friends: Boolean) -> Unit,
    onOpen: (capsuleId: String) -> Unit,
    onWrite: () -> Unit,
    onAddContact: (code: String) -> Unit,
    onForget: () -> Unit,
) {
    var menu: Boolean by remember { mutableStateOf(false) }
    var confirmForget: Boolean by remember { mutableStateOf(false) }
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Time Capsule")
                        Text(
                            "${state.me?.name} · " + if (state.connection == ConnectionState.CONNECTED) "online" else "offline",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                },
                actions = {
                    IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, contentDescription = "Menu") }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(text = { Text("Remove from this phone") }, onClick = { menu = false; confirmForget = true })
                    }
                },
            )
        },
        floatingActionButton = {
            if (!friendsTab) {
                ExtendedFloatingActionButton(onClick = onWrite, icon = { Icon(Icons.Filled.Add, contentDescription = null) }, text = { Text("Write") })
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding: PaddingValues ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            PrimaryTabRow(selectedTabIndex = if (friendsTab) 1 else 0) {
                Tab(selected = !friendsTab, onClick = { onTab(false) }, text = { Text("Capsules") })
                Tab(selected = friendsTab, onClick = { onTab(true) }, text = { Text("Friends") })
            }
            if (friendsTab) FriendsTab(state, onAddContact) else CapsulesTab(state.capsules, onOpen)
        }
    }
    if (confirmForget) {
        AlertDialog(
            onDismissRequest = { confirmForget = false },
            title = { Text("Remove from this phone?") },
            text = { Text("Your capsules stay with your friends and on the server, but this phone forgets them. Only your recovery phrase can bring them back.") },
            confirmButton = { TextButton(onClick = { confirmForget = false; onForget() }) { Text("Remove") } },
            dismissButton = { TextButton(onClick = { confirmForget = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun CapsulesTab(capsules: List<CapsuleView>, onOpen: (String) -> Unit) {
    if (capsules.isEmpty()) {
        Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
            Text("No capsules yet. Add a friend, then write one, or write one to yourself.", style = MaterialTheme.typography.bodyLarge)
        }
        return
    }
    val now: Instant = Instant.now()
    LazyColumn(contentPadding = PaddingValues(bottom = 96.dp)) {
        items(capsules, key = { it.id }) { capsule: CapsuleView ->
            ListItem(
                headlineContent = { Text(capsule.title) },
                overlineContent = { Text("From ${authorLabel(capsule)}") },
                supportingContent = { Text(statusLine(capsule, now)) },
                modifier = Modifier.clickable { onOpen(capsule.id) },
            )
            HorizontalDivider()
        }
    }
}

@Composable
private fun FriendsTab(state: CapsuleUiState, onAddContact: (String) -> Unit) {
    val context: Context = LocalContext.current
    var code: String by rememberSaveable { mutableStateOf("") }
    var showCard: Boolean by rememberSaveable { mutableStateOf(false) }
    val scan = androidx.activity.compose.rememberLauncherForActivityResult(ScanContract()) { result ->
        result.contents?.let { onAddContact(it) }
    }
    LazyColumn(contentPadding = PaddingValues(16.dp, 16.dp, 16.dp, 96.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Text("Your card", style = MaterialTheme.typography.titleMedium)
            Text(
                "Friends add you by scanning or pasting your card. It holds your name and the keys capsules are sealed to; it is not a secret.",
                style = MaterialTheme.typography.bodySmall,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
                OutlinedButton(onClick = { showCard = !showCard }) { Text(if (showCard) "Hide QR" else "Show QR") }
                OutlinedButton(onClick = { share(context, state.card.orEmpty()) }) { Text("Share") }
                OutlinedButton(onClick = { copy(context, state.card.orEmpty()) }) { Text("Copy") }
            }
            if (showCard && state.card != null) {
                Image(qrBitmap(state.card), contentDescription = "Your contact card", modifier = Modifier.padding(top = 8.dp).size(260.dp))
            }
        }
        item {
            Spacer(Modifier.height(8.dp))
            Text("Add a friend", style = MaterialTheme.typography.titleMedium)
            OutlinedTextField(
                value = code,
                onValueChange = { code = it },
                label = { Text("Paste their card") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
                Button(enabled = code.isNotBlank(), onClick = { onAddContact(code); code = "" }) { Text("Add") }
                OutlinedButton(onClick = { scan.launch(ScanOptions().setPrompt("Scan your friend's card").setBeepEnabled(false).setOrientationLocked(false)) }) {
                    Text("Scan QR")
                }
            }
        }
        item { Text("Friends", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 8.dp)) }
        if (state.contacts.isEmpty()) item { Text("Nobody yet.", style = MaterialTheme.typography.bodyMedium) }
        items(state.contacts, key = { it.person.groupId }) { contact: Contact ->
            ListItem(
                headlineContent = { Text(contact.person.name) },
                supportingContent = {
                    Text(
                        when (contact.verified) {
                            true -> "Verified"
                            null -> "Checking their card…"
                            false -> "This card does not match their account. Do not send to it."
                        },
                    )
                },
            )
        }
    }
}

private fun share(context: Context, text: String) {
    val intent: Intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
    context.startActivity(Intent.createChooser(intent, "Share your Time Capsule card"))
}

private fun copy(context: Context, text: String) {
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Time Capsule card", text))
}
