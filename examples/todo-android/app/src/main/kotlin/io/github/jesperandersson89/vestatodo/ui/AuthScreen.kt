package io.github.jesperandersson89.vestatodo.ui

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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.github.jesperandersson89.vestatodo.BuildConfig

@Composable
fun AuthScreen(
    busy: Boolean,
    error: String?,
    onSignIn: (relay: String, user: String, password: String) -> Unit,
    onSignUp: (relay: String, user: String, password: String) -> Unit,
    onEdit: () -> Unit,
) {
    var creating: Boolean by rememberSaveable { mutableStateOf(false) }
    var relay: String by rememberSaveable { mutableStateOf(BuildConfig.DEFAULT_RELAY) }
    var user: String by rememberSaveable { mutableStateOf("") }
    var password: String by rememberSaveable { mutableStateOf("") }

    Column(
        modifier = Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text("Vesta Todo", style = MaterialTheme.typography.headlineLarge)
        Text(
            "Shared lists without a central account server. Your login unlocks the same account on every device you use.",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(top = 8.dp, bottom = 24.dp),
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = !creating, onClick = { creating = false; onEdit() }, label = { Text("Sign in") })
            FilterChip(selected = creating, onClick = { creating = true; onEdit() }, label = { Text("Create account") })
        }
        Spacer(Modifier.height(16.dp))

        OutlinedTextField(
            value = user,
            onValueChange = { user = it; onEdit() },
            label = { Text("Username") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = password,
            onValueChange = { password = it; onEdit() },
            label = { Text("Password") },
            supportingText = if (creating) {
                { Text("At least 8 characters. There is no \"forgot password\": nobody else can reset it.") }
            } else {
                null
            },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = relay,
            onValueChange = { relay = it; onEdit() },
            label = { Text("Relay") },
            supportingText = { Text("Use wss:// for a real relay. Every device must use the same one.") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            modifier = Modifier.fillMaxWidth(),
        )

        if (error != null) {
            Text(error, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 12.dp))
        }
        Spacer(Modifier.height(16.dp))
        Button(
            enabled = !busy && user.isNotBlank() && password.isNotEmpty(),
            onClick = { if (creating) onSignUp(relay, user, password) else onSignIn(relay, user, password) },
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (busy) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                Spacer(Modifier.size(8.dp))
                Text("Working, this takes a moment…")
            } else {
                Text(if (creating) "Create account" else "Sign in")
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
            Text(
                if (creating) "Your key is encrypted with your password and stored on the relay; the relay never sees either."
                else "Signing in recovers your key from the relay with your password.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
