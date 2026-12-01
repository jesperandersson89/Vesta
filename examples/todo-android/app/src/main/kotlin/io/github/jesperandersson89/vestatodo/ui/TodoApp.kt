package io.github.jesperandersson89.vestatodo.ui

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
import io.github.jesperandersson89.vestatodo.data.ListDetail
import io.github.jesperandersson89.vestatodo.data.TodoUiState

@Composable
fun TodoApp(viewModel: TodoViewModel) {
    val state: TodoUiState by viewModel.state.collectAsStateWithLifecycle()
    val restoring: Boolean by viewModel.restoring.collectAsStateWithLifecycle()
    val busy: Boolean by viewModel.busy.collectAsStateWithLifecycle()
    val authError: String? by viewModel.authError.collectAsStateWithLifecycle()
    val openList: String? by viewModel.openList.collectAsStateWithLifecycle()
    val snackbar: SnackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(viewModel) { viewModel.messages.collect { snackbar.showSnackbar(it) } }

    MaterialTheme {
        Surface(Modifier.fillMaxSize()) {
            val detail: ListDetail? = openList?.let { state.details[it] }
            when {
                restoring -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                state.session == null -> AuthScreen(
                    busy = busy,
                    error = authError,
                    onSignIn = viewModel::signIn,
                    onSignUp = viewModel::signUp,
                    onEdit = viewModel::clearAuthError,
                )
                detail != null -> {
                    val listId: String = detail.entry.id
                    BackHandler { viewModel.open(null) }
                    ListScreen(
                        detail = detail,
                        snackbar = snackbar,
                        actions = ListActions(
                            onBack = { viewModel.open(null) },
                            onAdd = { viewModel.addItem(listId, it) },
                            onToggle = { todo, done -> viewModel.setDone(listId, todo.id, done) },
                            onRemove = { viewModel.removeItem(listId, it.id) },
                            onRetry = { viewModel.retry(listId) },
                            onLeave = { viewModel.leave(listId) },
                            inviteCode = { viewModel.inviteCode(listId) },
                            onApprove = viewModel::approve,
                            onDecline = viewModel::decline,
                            onAddMember = { viewModel.addMember(listId, it) },
                        ),
                    )
                }
                else -> ListsScreen(
                    state = state,
                    snackbar = snackbar,
                    onOpen = viewModel::open,
                    onCreate = viewModel::createList,
                    onJoin = viewModel::joinWithCode,
                    onAccept = viewModel::accept,
                    onDismiss = viewModel::dismiss,
                    onSignOut = viewModel::signOut,
                )
            }
        }
    }
}
