package com.tonybenoy.smbdrop.ui

import android.content.Context
import android.content.ContextWrapper
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.tonybenoy.smbdrop.App
import com.tonybenoy.smbdrop.data.Crypto
import com.tonybenoy.smbdrop.data.Lock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

private const val AUTH = BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL

/** Fingerprint, face or screen-lock PIN. False when cancelled or when the phone has no screen lock. */
suspend fun authenticate(context: Context, title: String): Boolean {
    var c = context
    while (c !is FragmentActivity) c = (c as? ContextWrapper)?.baseContext ?: return false
    val activity: FragmentActivity = c
    if (BiometricManager.from(activity).canAuthenticate(AUTH) != BiometricManager.BIOMETRIC_SUCCESS) return false
    return suspendCancellableCoroutine { done ->
        val prompt = BiometricPrompt(activity, ContextCompat.getMainExecutor(activity), object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) { if (done.isActive) done.resume(true) }
            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) { if (done.isActive) done.resume(false) }
        })
        prompt.authenticate(BiometricPrompt.PromptInfo.Builder().setTitle(title).setAllowedAuthenticators(AUTH).build())
        done.invokeOnCancellation { prompt.cancelAuthentication() }
    }
}

private class Ask(val title: String, val creating: Boolean, val wrong: Boolean) {
    val answer = CompletableDeferred<Pair<String, Boolean>?>()     // password, remember
}

/** Finds the password for an encrypted file: saved ones first (behind fingerprint / PIN), then asks. */
class Unlocker(private val context: Context) {
    private var ask by mutableStateOf<Ask?>(null)
    private var openUntil = 0L

    private suspend fun prompt(title: String, creating: Boolean, wrong: Boolean = false): Pair<String, Boolean>? {
        val a = Ask(title, creating, wrong)
        ask = a
        return try { a.answer.await() } finally { if (ask === a) ask = null }
    }

    private suspend fun saved(): List<String> {
        val app = context.applicationContext as App
        val secrets = app.db.destinations().list().map { it.encSecret } +
            app.db.backups().all().first().map { it.encSecret } + app.prefs.get().vault
        return secrets.filter { it.isNotEmpty() }
    }

    /** Keystore-encrypted password that opens the file starting with [head], or null if the user gave up. */
    suspend fun passwordFor(format: String, head: ByteArray): String? {
        val app = context.applicationContext as App
        val secrets = saved()
        if (secrets.isNotEmpty()) {
            val allowed = !app.prefs.get().encAuth || System.currentTimeMillis() < openUntil ||
                authenticate(context, tr("Unlock saved passwords")).also { if (it) openUntil = System.currentTimeMillis() + 5 * 60_000 }
            if (allowed) {
                val hit = withContext(Dispatchers.Default) {
                    secrets.map { it to Crypto.decrypt(it) }.distinctBy { it.second }
                        .firstOrNull { it.second.isNotEmpty() && Lock.opens(format, head, it.second) }
                }
                if (hit != null) return hit.first
            }
        }
        var wrong = false
        while (true) {
            val (password, remember) = prompt(tr("Password needed"), creating = false, wrong = wrong) ?: return null
            if (withContext(Dispatchers.Default) { Lock.opens(format, head, password) }) {
                val secret = Crypto.encrypt(password)
                if (remember) app.prefs.remember(secret)
                return secret
            }
            wrong = true
        }
    }

    /** Asks for a new upload password, typed twice. Returns it Keystore-encrypted. */
    suspend fun newPassword(): String? {
        val app = context.applicationContext as App
        val (password, remember) = prompt(tr("Encryption password"), creating = true) ?: return null
        return Crypto.encrypt(password).also { if (remember) app.prefs.remember(it) }
    }

    @Composable
    fun Dialog() {
        val a = ask ?: return
        var password by remember(a) { mutableStateOf("") }
        var repeat by remember(a) { mutableStateOf("") }
        var remember by remember(a) { mutableStateOf(false) }
        AlertDialog(onDismissRequest = { a.answer.complete(null) },
            title = { Text(a.title) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    PasswordField(password, tr("Password")) { password = it }
                    if (a.creating) { PasswordField(repeat, tr("Repeat password")) { repeat = it }; ForgottenWarning() }
                    if (a.wrong) Text(tr("Wrong encryption password"), color = danger())
                    SwitchRow(tr("Remember password"), null, remember) { remember = it }
                }
            },
            confirmButton = { TextButton({ a.answer.complete(password to remember) }, enabled = password.isNotEmpty() && (!a.creating || password == repeat)) { Text(tr("OK")) } },
            dismissButton = { TextButton({ a.answer.complete(null) }) { Text(tr("Cancel")) } })
    }
}

@Composable
fun rememberUnlocker(): Unlocker {
    val context = LocalContext.current
    return remember { Unlocker(context) }
}

@Composable
fun PasswordField(value: String, label: String, onChange: (String) -> Unit) {
    OutlinedTextField(value, onChange, label = { Text(label) }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth())
}

@Composable
fun ForgottenWarning() {
    Text(tr("A forgotten password can't be recovered, and the files stay locked. File names are not hidden."),
        style = MaterialTheme.typography.bodySmall, color = warning())
}

@Composable
fun FormatChips(format: String, onChange: (String) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(format == Lock.ZIP, { onChange(Lock.ZIP) }, { Text("ZIP (AES-256)") })
        FilterChip(format == Lock.AGE, { onChange(Lock.AGE) }, { Text("age") })
    }
    Text(if (format == Lock.ZIP) tr("Opens with 7-Zip, WinRAR or Keka. Use a long password: this format is easier to guess.")
        else tr("Harder to guess. On a computer, open the files with the free \"age\" tool."), style = MaterialTheme.typography.bodySmall)
}
