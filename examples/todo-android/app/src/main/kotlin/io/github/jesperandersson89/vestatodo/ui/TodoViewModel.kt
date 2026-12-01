package io.github.jesperandersson89.vestatodo.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import io.github.jesperandersson89.vestatodo.BuildConfig
import io.github.jesperandersson89.vestatodo.TodoApplication
import io.github.jesperandersson89.vestatodo.data.Invitation
import io.github.jesperandersson89.vestatodo.data.JoinRequest
import io.github.jesperandersson89.vestatodo.data.TodoException
import io.github.jesperandersson89.vestatodo.data.TodoRepository
import io.github.jesperandersson89.vestatodo.data.TodoUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class TodoViewModel(private val repository: TodoRepository) : ViewModel() {
    val state: StateFlow<TodoUiState> = repository.state

    private val notices: MutableSharedFlow<String> = MutableSharedFlow(extraBufferCapacity = 16)

    /** Everything worth a snackbar: relay notices plus failures of the user's own actions. */
    val messages: SharedFlow<String> = notices.asSharedFlow()

    private val restoringFlow: MutableStateFlow<Boolean> = MutableStateFlow(true)
    val restoring: StateFlow<Boolean> = restoringFlow.asStateFlow()

    private val busyFlow: MutableStateFlow<Boolean> = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = busyFlow.asStateFlow()

    private val authErrorFlow: MutableStateFlow<String?> = MutableStateFlow(null)
    val authError: StateFlow<String?> = authErrorFlow.asStateFlow()

    private val openListFlow: MutableStateFlow<String?> = MutableStateFlow(null)
    val openList: StateFlow<String?> = openListFlow.asStateFlow()

    init {
        viewModelScope.launch { repository.messages.collect { notices.emit(it) } }
        viewModelScope.launch {
            try {
                repository.restoreSession()
            } finally {
                restoringFlow.value = false
            }
        }
    }

    fun open(listId: String?) {
        openListFlow.value = listId
    }

    fun signIn(user: String, password: String) = auth { repository.signIn(BuildConfig.RELAY_URL, user, password) }

    fun signUp(user: String, password: String) = auth { repository.signUp(BuildConfig.RELAY_URL, user, password) }

    private fun auth(block: suspend () -> Unit) {
        viewModelScope.launch {
            busyFlow.value = true
            authErrorFlow.value = null
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: TodoException) {
                authErrorFlow.value = e.message
            } catch (e: Exception) {
                authErrorFlow.value = e.message ?: "Something went wrong."
            } finally {
                busyFlow.value = false
            }
        }
    }

    fun clearAuthError() {
        authErrorFlow.value = null
    }

    fun signOut() = act {
        openListFlow.value = null
        repository.signOut()
    }

    fun createList(title: String) = act { open(repository.createList(title)) }

    fun joinWithCode(code: String) = act {
        repository.joinWithCode(code)
        notices.emit("Request sent. The list appears once the owner approves.")
    }

    fun leave(listId: String) = act {
        openListFlow.value = null
        repository.leaveList(listId)
    }

    fun addItem(listId: String, title: String) = act { repository.addItem(listId, title) }

    fun setDone(listId: String, itemId: String, done: Boolean) = act { repository.setDone(listId, itemId, done) }

    fun removeItem(listId: String, itemId: String) = act { repository.removeItem(listId, itemId) }

    fun inviteCode(listId: String): String = repository.inviteCode(listId)

    fun approve(request: JoinRequest) = act { repository.approve(request) }

    fun decline(request: JoinRequest) = act { repository.decline(request) }

    fun addMember(listId: String, memberId: String) = act {
        repository.addMemberById(listId, memberId)
        notices.emit("Added. The list appears on their device.")
    }

    fun accept(invitation: Invitation) = act { repository.acceptInvitation(invitation) }

    fun dismiss(invitation: Invitation) = act { repository.dismissInvitation(invitation) }

    fun retry(listId: String) = act { repository.retryList(listId) }

    private fun act(block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: TodoException) {
                notices.emit(e.message ?: "Something went wrong.")
            } catch (e: Exception) {
                notices.emit(e.message ?: "Something went wrong.")
            }
        }
    }

    companion object {
        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val app: TodoApplication = this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY] as TodoApplication
                TodoViewModel(app.repository)
            }
        }
    }
}
