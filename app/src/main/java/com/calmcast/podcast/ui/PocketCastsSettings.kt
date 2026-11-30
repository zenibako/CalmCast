package com.calmcast.podcast.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mudita.mmd.components.buttons.ButtonMMD
import com.mudita.mmd.components.buttons.OutlinedButtonMMD
import com.mudita.mmd.components.text.TextMMD
import com.mudita.mmd.components.text_field.TextFieldMMD
import java.text.DateFormat
import java.util.Date

/** Pocket Casts account and sync controls, shown on the Settings "Sync" tab. */
@Composable
fun PocketCastsSettings(
    signedInEmail: String?,
    isBusy: Boolean,
    status: String?,
    lastSyncAt: Long,
    onSignIn: (email: String, password: String) -> Unit,
    onSyncNow: () -> Unit,
    onSignOut: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp)
    ) {
        TextMMD(text = "Pocket Casts", fontSize = 18.sp, fontWeight = FontWeight.Bold)
        Spacer(modifier = Modifier.height(8.dp))

        if (signedInEmail == null) {
            SignedOutContent(isBusy = isBusy, status = status, onSignIn = onSignIn)
        } else {
            TextMMD(text = "Signed in as $signedInEmail", fontSize = 16.sp)
            Spacer(modifier = Modifier.height(4.dp))
            TextMMD(
                text = if (lastSyncAt > 0) {
                    "Last synced " + DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                        .format(Date(lastSyncAt))
                } else {
                    "Not synced yet"
                },
                fontSize = 14.sp
            )
            if (!status.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                TextMMD(text = status, fontSize = 14.sp)
            }
            Spacer(modifier = Modifier.height(16.dp))
            ButtonMMD(
                onClick = onSyncNow,
                enabled = !isBusy,
                modifier = Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(vertical = 16.dp)
            ) {
                Text(if (isBusy) "Syncing…" else "Sync now")
            }
            Spacer(modifier = Modifier.height(12.dp))
            OutlinedButtonMMD(
                onClick = onSignOut,
                enabled = !isBusy,
                modifier = Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(vertical = 16.dp)
            ) {
                Text("Sign out")
            }
        }

        Spacer(modifier = Modifier.height(16.dp))
        TextMMD(
            text = "Podcasts you follow in Pocket Casts are added here, and listening " +
                "positions sync both ways. Podcasts you only follow in CalmCast stay on this phone.",
            fontSize = 14.sp
        )
    }
}

@Composable
private fun SignedOutContent(
    isBusy: Boolean,
    status: String?,
    onSignIn: (String, String) -> Unit
) {
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }

    TextMMD(
        text = "Sign in with your Pocket Casts email and password. Your password is sent only " +
            "to Pocket Casts and is not stored on this phone.",
        fontSize = 14.sp
    )
    Spacer(modifier = Modifier.height(12.dp))
    TextFieldMMD(
        value = email,
        onValueChange = { email = it },
        label = { Text("Email") },
        singleLine = true,
        enabled = !isBusy,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
        modifier = Modifier.fillMaxWidth()
    )
    Spacer(modifier = Modifier.height(12.dp))
    TextFieldMMD(
        value = password,
        onValueChange = { password = it },
        label = { Text("Password") },
        singleLine = true,
        enabled = !isBusy,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        modifier = Modifier.fillMaxWidth()
    )
    if (!status.isNullOrBlank()) {
        Spacer(modifier = Modifier.height(8.dp))
        TextMMD(text = status, fontSize = 14.sp)
    }
    Spacer(modifier = Modifier.height(16.dp))
    ButtonMMD(
        onClick = {
            onSignIn(email, password)
            password = ""
        },
        enabled = !isBusy && email.isNotBlank() && password.isNotBlank(),
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(vertical = 16.dp)
    ) {
        Text(if (isBusy) "Signing in…" else "Sign in")
    }
}
