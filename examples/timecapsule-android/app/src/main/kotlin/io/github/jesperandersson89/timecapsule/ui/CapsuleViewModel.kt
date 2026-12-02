package io.github.jesperandersson89.timecapsule.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import io.github.jesperandersson89.timecapsule.BuildConfig
import io.github.jesperandersson89.timecapsule.CapsuleApplication
import io.github.jesperandersson89.timecapsule.data.CapsuleRepository
import io.github.jesperandersson89.timecapsule.data.CapsuleUiState
import io.github.jesperandersson89.timecapsule.data.Draft
import io.github.jesperandersson89.timecapsule.data.PendingSetup
import io.github.jesperandersson89.timecapsule.data.Person
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Which screen is in front; the account state decides between onboarding and the main screens. */
sealed interface Screen {
    data object Capsules : Screen

    data object Friends : Screen

    data object Write : Screen

    data class Capsule(val id: String) : Screen
}

class CapsuleViewModel(private val repository: CapsuleRepository) : ViewModel() {
    val state: StateFlow<CapsuleUiState> = repository.state

    private val notices: MutableSharedFlow<String> = MutableSharedFlow(extraBufferCapacity = 16)

    /** Everything worth a snackbar: relay notices plus failures of the user's own actions. */
    val messages: SharedFlow<String> = notices.asSharedFlow()

    private val restoringFlow: MutableStateFlow<Boolean> = MutableStateFlow(true)
    val restoring: StateFlow<Boolean> = restoringFlow.asStateFlow()

    private val busyFlow: MutableStateFlow<Boolean> = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = busyFlow.asStateFlow()

    private val errorFlow: MutableStateFlow<String?> = MutableStateFlow(null)

    /** An error for the onboarding screens, shown inline rather than as a snackbar. */
    val error: StateFlow<String?> = errorFlow.asStateFlow()

    private val pendingFlow: MutableStateFlow<PendingSetup?> = MutableStateFlow(null)

    /** A setup whose phrase is on screen; null once it is confirmed (or abandoned). */
    val pending: StateFlow<PendingSetup?> = pendingFlow.asStateFlow()

    private val screenFlow: MutableStateFlow<Screen> = MutableStateFlow(Screen.Capsules)
    val screen: StateFlow<Screen> = screenFlow.asStateFlow()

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

    fun show(screen: Screen) {
        screenFlow.value = screen
    }

    fun refresh() = repository.refresh()

    fun clearError() {
        errorFlow.value = null
    }

    fun beginSetup(name: String) {
        errorFlow.value = null
        try {
            pendingFlow.value = repository.beginSetup(name)
        } catch (e: Exception) {
            errorFlow.value = e.message
        }
    }

    fun abandonSetup() {
        pendingFlow.value = null
    }

    /** Called with the three words the user typed back; publishes the account only when they match. */
    fun confirmSetup(answers: List<String>) {
        val setup: PendingSetup = pendingFlow.value ?: return
        if (!setup.checks(answers)) {
            errorFlow.value = "Those words do not match. Check what you wrote down."
            return
        }
        onboarding {
            repository.finishSetup(BuildConfig.RELAY_URL, setup)
            pendingFlow.value = null
        }
    }

    fun restore(phrase: String, name: String) = onboarding { repository.restore(BuildConfig.RELAY_URL, phrase, name) }

    fun addContact(code: String) = act {
        val person: Person = repository.addContact(code)
        notices.emit("${person.name} added.")
    }

    fun send(draft: Draft) = act {
        busyFlow.value = true
        try {
            val id: String = repository.sendCapsule(draft)
            screenFlow.value = Screen.Capsule(id)
            notices.emit("Sealed and sent.")
        } finally {
            busyFlow.value = false
        }
    }

    fun forgetThisPhone() = act {
        screenFlow.value = Screen.Capsules
        repository.forgetThisPhone()
    }

    private fun onboarding(block: suspend () -> Unit) {
        viewModelScope.launch {
            busyFlow.value = true
            errorFlow.value = null
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                errorFlow.value = e.message ?: "Something went wrong."
            } finally {
                busyFlow.value = false
            }
        }
    }

    private fun act(block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                notices.emit(e.message ?: "Something went wrong.")
            }
        }
    }

    companion object {
        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val app: CapsuleApplication = this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY] as CapsuleApplication
                CapsuleViewModel(app.repository)
            }
        }
    }
}
