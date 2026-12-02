package io.github.jesperandersson89.timecapsule.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.jesperandersson89.timecapsule.data.CapsuleUiState
import io.github.jesperandersson89.timecapsule.data.CapsuleView
import io.github.jesperandersson89.timecapsule.data.PendingSetup

@Composable
fun CapsuleApp(viewModel: CapsuleViewModel) {
    val state: CapsuleUiState by viewModel.state.collectAsStateWithLifecycle()
    val restoring: Boolean by viewModel.restoring.collectAsStateWithLifecycle()
    val busy: Boolean by viewModel.busy.collectAsStateWithLifecycle()
    val error: String? by viewModel.error.collectAsStateWithLifecycle()
    val pending: PendingSetup? by viewModel.pending.collectAsStateWithLifecycle()
    val screen: Screen by viewModel.screen.collectAsStateWithLifecycle()
    val snackbar: SnackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(viewModel) { viewModel.messages.collect { snackbar.showSnackbar(it) } }

    MaterialTheme {
        Surface(Modifier.fillMaxSize()) {
            when {
                restoring -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                state.me == null && pending != null -> {
                    BackHandler { viewModel.abandonSetup() }
                    PhraseScreen(pending!!, busy, error, onConfirm = viewModel::confirmSetup, onBack = viewModel::abandonSetup, onEdit = viewModel::clearError)
                }
                state.me == null -> WelcomeScreen(busy, error, onStart = viewModel::beginSetup, onRestore = viewModel::restore, onEdit = viewModel::clearError)
                else -> Main(viewModel, state, screen, busy, snackbar)
            }
        }
    }
}

@Composable
private fun Main(viewModel: CapsuleViewModel, state: CapsuleUiState, screen: Screen, busy: Boolean, snackbar: SnackbarHostState) {
    when (screen) {
        is Screen.Capsule -> {
            BackHandler { viewModel.show(Screen.Capsules) }
            val capsule: CapsuleView? = state.capsules.firstOrNull { it.id == screen.id }
            CapsuleScreen(capsule, state.me!!, onBack = { viewModel.show(Screen.Capsules) })
        }
        Screen.Write -> {
            BackHandler { viewModel.show(Screen.Capsules) }
            WriteScreen(state, busy, snackbar, onSend = viewModel::send, onBack = { viewModel.show(Screen.Capsules) })
        }
        Screen.Capsules, Screen.Friends -> HomeScreen(
            state = state,
            friendsTab = screen == Screen.Friends,
            snackbar = snackbar,
            onTab = { viewModel.show(if (it) Screen.Friends else Screen.Capsules) },
            onOpen = { viewModel.show(Screen.Capsule(it)) },
            onWrite = { viewModel.show(Screen.Write) },
            onAddContact = viewModel::addContact,
            onForget = viewModel::forgetThisPhone,
        )
    }
}
