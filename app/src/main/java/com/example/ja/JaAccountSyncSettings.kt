package com.example.ja

import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.material3.Surface
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/** Shared code for the existing sign-in-screen test unlock and the hidden settings reveal. */
internal const val JA_TEST_UNLOCK_CODE = "192168"

@Composable
private fun jaAccountFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedTextColor = Color.White,
    unfocusedTextColor = Color.White,
    focusedBorderColor = Color.White,
    unfocusedBorderColor = Color(0xFF718096),
    focusedLabelColor = Color.White,
    unfocusedLabelColor = Color.LightGray,
    cursorColor = Color(0xFFE5A43B)
)

private data class JaAuthCallback(val type: String, val accessToken: String, val refreshToken: String, val error: String = "")

private fun parseJaAuthCallback(raw: String): JaAuthCallback? = runCatching {
    val uri = Uri.parse(raw)
    require(uri.scheme == "ja" && uri.host == "auth" && uri.path == "/callback")
    val fragment = uri.fragment.orEmpty()
    val values = Uri.parse("https://callback.invalid/?${fragment}")
    fun value(key: String) = uri.getQueryParameter(key) ?: values.getQueryParameter(key).orEmpty()
    JaAuthCallback(
        type = value("type"),
        accessToken = value("access_token"),
        refreshToken = value("refresh_token"),
        error = value("error_description").ifBlank { value("error") }
    )
}.getOrNull()

private const val ACCOUNT_SYNC_DETAILS = "JA syncs movie and TV favorites, resume positions, watch history, search history, Music favorites and playlists, Internet Radio favorites and recently played stations, IPTV favorites and ordering, the Adult Only PIN verifier, saved preferences, playback source choices, and your Deezer session. Radio station details, including public stream URLs, are included so saved stations work on your other devices. The Adult Only PIN itself is never uploaded; JA syncs only its salted password hash and group setting. Signing in merges this device with your account so existing data on either side is kept. Changes sync while JA is open and when it moves to the background. Deezer credentials use Supabase-managed encryption at rest; the JA account session and temporary weather/catalog caches stay on this device."

@Composable
internal fun JaAccountSyncSettings(
    dao: WatchDao,
    modifier: Modifier = Modifier,
    authCallbackUri: String? = null,
    showIntro: Boolean = true,
    onConsumeAuthCallback: () -> Unit = {},
    onCloudDataApplied: () -> Unit = {},
    onAuthenticated: () -> Unit = {},
    onSignedOut: () -> Unit = {}
) {
    val context = LocalContext.current.applicationContext
    val account = remember { JaAccountSync(context, dao) }
    val scope = rememberCoroutineScope()
    var session by remember { mutableStateOf(account.session()) }
    var email by remember { mutableStateOf(session?.email.orEmpty()) }
    var password by remember { mutableStateOf("") }
    var confirmPassword by remember { mutableStateOf("") }
    var recoveryToken by remember { mutableStateOf<Pair<String, String>?>(null) }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var confirmSyncChoice by remember { mutableStateOf<String?>(null) }
    var showDetails by remember { mutableStateOf(false) }
    fun runTask(task: suspend () -> String) {
        if (busy) return
        busy = true
        message = "Working…"
        scope.launch {
            var completed = false
            message = try { task().also {
                completed = true
                if (it.startsWith("Downloaded") || it.startsWith("Merged")) onCloudDataApplied()
            } }
            catch (e: Exception) { e.message ?: "Account request failed." }
            session = account.session()
            busy = false
            if (completed) { if (session != null) onAuthenticated() else onSignedOut() }
        }
    }
    LaunchedEffect(authCallbackUri) {
        val raw = authCallbackUri ?: return@LaunchedEffect
        val callback = parseJaAuthCallback(raw)
        if (callback == null) {
            message = "This link is not a valid JA account link. Request a new email from JA."
        } else if (callback.error.isNotBlank()) {
            message = "Supabase could not complete the link: ${callback.error.replace('+', ' ')}"
        } else if (callback.accessToken.isBlank() || callback.refreshToken.isBlank()) {
            message = "The email link did not include a JA sign-in token. Check Supabase's email template and request a new link."
        } else if (callback.type == "recovery") {
            recoveryToken = callback.accessToken to callback.refreshToken
            message = "Email verified for password recovery. Enter a new password below."
        } else {
            message = runCatching { account.acceptEmailConfirmation(callback.accessToken, callback.refreshToken) }
                .getOrElse { it.message ?: "Could not verify the email." }
            session = account.session()
            if (session != null) onAuthenticated()
        }
        onConsumeAuthCallback()
    }
    Column(modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (session == null) {
            OutlinedTextField(value = email, onValueChange = { email = it.trim() }, modifier = Modifier.fillMaxWidth(),
                label = { JaSettingsText("Email") }, singleLine = true,
                colors = jaAccountFieldColors())
            if (recoveryToken != null) {
                OutlinedTextField(value = password, onValueChange = { password = it }, modifier = Modifier.fillMaxWidth(),
                    label = { JaSettingsText("New password") }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
                    colors = jaAccountFieldColors())
                OutlinedTextField(value = confirmPassword, onValueChange = { confirmPassword = it }, modifier = Modifier.fillMaxWidth(),
                    label = { JaSettingsText("Confirm new password") }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
                    colors = jaAccountFieldColors())
                TvFocusButton(enabled = !busy && password.length >= 6 && password == confirmPassword,
                    colors = jaButtonColors(true),
                    onClick = {
                        val tokens = recoveryToken
                        if (tokens != null) runTask {
                            account.completePasswordReset(tokens.first, tokens.second, password)
                                .also { password = ""; confirmPassword = ""; recoveryToken = null }
                        }
                    }) { JaSettingsText("Set password") }
            } else {
                OutlinedTextField(value = password, onValueChange = { password = it }, modifier = Modifier.fillMaxWidth(),
                    label = { JaSettingsText("Password") }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
                    colors = jaAccountFieldColors())
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
                    TvFocusButton(enabled = !busy && email.contains("@") && password.length >= 6,
                        colors = jaButtonColors(true),
                        onClick = { runTask { account.signUp(email, password).also {
                            password = ""
                            if (account.session() != null) account.sync()
                        } } }) {
                        JaSettingsText("Create account")
                    }
                    TvFocusButton(enabled = !busy && email.contains("@") && password.isNotEmpty(),
                        colors = jaButtonColors(true),
                        onClick = { runTask { account.signIn(email, password); password = ""; session = account.session(); account.sync() } }) {
                        JaSettingsText("Sign in")
                    }
                }
                TvFocusButton(enabled = !busy && email.contains("@"),
                    colors = jaButtonColors(),
                    onClick = { runTask { account.sendPasswordReset(email) } }) { JaSettingsText("Forgot password?") }
            }
        } else {
            JaSettingsText("Signed in as ${session?.email}", color = Color.White, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            TvFocusButton(enabled = !busy, onClick = { runTask { account.sync() } }) { JaSettingsText("Sync now") }
            if (jaPhoneUi()) {
                TvFocusButton(enabled = !busy, onClick = { confirmSyncChoice = "download" }) { JaSettingsText("Download cloud data") }
                TvFocusButton(enabled = !busy, onClick = { confirmSyncChoice = "upload" }) { JaSettingsText("Upload this device") }
                Spacer(Modifier.height(16.dp))
            } else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
                TvFocusButton(enabled = !busy, onClick = { confirmSyncChoice = "download" }) { JaSettingsText("Download cloud data") }
                TvFocusButton(enabled = !busy, onClick = { confirmSyncChoice = "upload" }) { JaSettingsText("Upload this device") }
            }
            TvFocusButton(enabled = !busy, onClick = {
                runTask { account.signOut().let { "Signed out. This device's saved data remains here." } }
            }) { JaSettingsText("Sign out") }
            JaSettingsText("Automatic sync merges saved items and preserves data from both this device and your JA account.",
                color = Color(0xFFCBD5DE), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        }
        if (showIntro) {
            TvFocusButton(onClick = { showDetails = true }, colors = jaButtonColors()) { JaSettingsText("Details") }
        }
        if (showDetails) {
            AlertDialog(
                onDismissRequest = { showDetails = false },
                title = { JaSettingsText("JA account sync") },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) { JaSettingsText(ACCOUNT_SYNC_DETAILS) }
                },
                confirmButton = {
                    TvFocusButton(onClick = { showDetails = false }, colors = jaButtonColors()) { JaSettingsText("Close") }
                }
            )
        }
        if (message.isNotBlank()) JaSettingsText(message, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        confirmSyncChoice?.let { direction ->
            val isDownload = direction == "download"
            AlertDialog(
                onDismissRequest = { confirmSyncChoice = null },
                title = { JaSettingsText(if (isDownload) "Replace device data?" else "Replace cloud data?") },
                text = { JaSettingsText(if (isDownload)
                    "This replaces saved JA data on this device with the cloud copy. Use Sync now to merge both copies."
                else "This replaces the saved cloud copy with this device's data. Use Sync now to merge both copies.") },
                confirmButton = {
                    TvFocusButton(onClick = {
                        confirmSyncChoice = null
                        runTask { account.chooseSync(direction) }
                    }, colors = jaButtonColors(true)) {
                        JaSettingsText(if (isDownload) "Replace device data" else "Replace cloud data")
                    }
                },
                dismissButton = {
                    TvFocusButton(onClick = { confirmSyncChoice = null },
                        colors = jaButtonColors()) { JaSettingsText("Cancel") }
                }
            )
        }
        Spacer(Modifier.height(4.dp))
    }
}

@Composable
internal fun JaRequiredAccountGate(
    dao: WatchDao,
    authCallbackUri: String? = null,
    onConsumeAuthCallback: () -> Unit = {},
    onTestUnlock: () -> Unit = {},
    onAuthenticated: () -> Unit
) {
    var logoTapCount by remember { mutableStateOf(0) }
    var showUnlockPrompt by remember { mutableStateOf(false) }
    var unlockCode by remember { mutableStateOf("") }
    var unlockError by remember { mutableStateOf("") }
    Surface(Modifier.fillMaxSize(), color = Color(0xFF101820), contentColor = Color.White) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 24.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp, Alignment.CenterVertically), horizontalAlignment = Alignment.CenterHorizontally) {
            Card(Modifier.fillMaxWidth(), shape = androidx.compose.foundation.shape.RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF1B2A37), contentColor = Color.White)) {
                Column(Modifier.fillMaxWidth().padding(24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Image(
                        painter = painterResource(R.mipmap.ic_launcher_foreground),
                        contentDescription = "JA app logo",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.size(72.dp).clickable {
                            logoTapCount += 1
                            if (logoTapCount >= 7) {
                                showUnlockPrompt = true
                                unlockCode = ""
                                unlockError = ""
                                logoTapCount = 0
                            }
                        }
                    )
                    Text("Welcome", color = Color.White, fontSize = 25.sp, fontWeight = FontWeight.SemiBold)
                    Text("Sign in or create an account to continue. Your saved data can sync across your devices.", color = Color(0xFFCBD5DE), fontSize = 16.sp)
                    JaAccountSyncSettings(dao, authCallbackUri = authCallbackUri, showIntro = false,
                        onConsumeAuthCallback = onConsumeAuthCallback, onAuthenticated = onAuthenticated)
                }
            }
        }
        if (showUnlockPrompt) {
            AlertDialog(
                onDismissRequest = { showUnlockPrompt = false },
                title = { Text("Test access") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Enter the test unlock code to continue without signing in.")
                        OutlinedTextField(value = unlockCode, onValueChange = { unlockCode = it; unlockError = "" },
                            label = { Text("Unlock code") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), colors = jaAccountFieldColors())
                        if (unlockError.isNotBlank()) Text(unlockError, color = Color(0xFFFF8A80))
                    }
                },
                confirmButton = {
                    TvFocusButton(onClick = {
                        if (unlockCode == JA_TEST_UNLOCK_CODE) {
                            showUnlockPrompt = false
                            onTestUnlock()
                        } else unlockError = "That code is not correct."
                    }, colors = jaButtonColors(true)) { Text("Unlock") }
                },
                dismissButton = { TvFocusButton(onClick = { showUnlockPrompt = false }, colors = jaButtonColors()) { Text("Cancel") } }
            )
        }
    }
}
