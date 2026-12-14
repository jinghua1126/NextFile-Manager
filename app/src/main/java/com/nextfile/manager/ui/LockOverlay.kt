package com.nextfile.manager.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.nextfile.manager.R
import com.nextfile.manager.data.Preferences
import com.nextfile.manager.security.AppLock
import com.nextfile.manager.security.BiometricGate
import com.nextfile.manager.security.Unlock
import com.nextfile.manager.security.findFragmentActivity

/**
 * Full-screen lock that sits **above** the app instead of replacing it.
 *
 * The content below stays composed on purpose: if the user was in the middle of
 * an export/import (SAF picker), the ActivityResultLauncher must still be
 * registered when the picker returns, otherwise the result is silently dropped.
 * The overlay consumes every pointer event and the back key, so nothing behind
 * it can be touched while locked.
 */
@Composable
fun LockOverlay(onUnlocked: () -> Unit) {
    val context = LocalContext.current
    val activity = remember(context) { context.findFragmentActivity() }
    val canAuth = remember(context) { BiometricGate.available(context) }
    var attempts by remember { mutableIntStateOf(0) }
    var errorText by remember { mutableStateOf<String?>(null) }
    val failed = stringResource(R.string.fp_failed)
    val unavailable = stringResource(R.string.fp_no_enroll)

    suspend fun prompt() {
        val host = activity ?: run {
            errorText = unavailable
            return
        }
        errorText = null
        when (
            val answer = BiometricGate.prompt(
                host,
                title = context.getString(R.string.fp_title),
                subtitle = context.getString(R.string.fp_subtitle),
                negativeText = context.getString(R.string.fp_cancel),
            )
        ) {
            Unlock.Granted -> {
                AppLock.onUnlocked()
                onUnlocked()
            }
            // Dismissing the sheet is a normal answer, not a failure: stay
            // locked and wait for the user to press 解锁 again instead of
            // nagging with a toast.
            Unlock.Aborted -> errorText = null
            is Unlock.Failed -> errorText =
                answer.why.takeIf { it.isNotBlank() }?.toString() ?: failed
        }
    }

    // Offer the prompt once on entry; never loop it automatically, otherwise a
    // "too many attempts" error would re-open the system dialog forever. The
    // short delay lets the Activity reach RESUMED first — a DialogFragment shown
    // during onCreate can be dropped by the system.
    LaunchedEffect(attempts) {
        if (canAuth) {
            kotlinx.coroutines.delay(350)
            prompt()
        }
    }

    BackHandler(enabled = true) {
        // Swallow back: the app must not be dismissed from behind the lock.
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(paneSurface(0))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) { /* absorb taps aimed at the content behind */ },
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier.padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Icon(
                Icons.Outlined.Lock, null,
                modifier = Modifier.size(64.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.height(20.dp))
            Text(
                stringResource(R.string.fp_lock_msg),
                style = MaterialTheme.typography.titleLarge,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                errorText ?: stringResource(R.string.fp_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = if (errorText != null) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.widthIn(max = 320.dp),
            )
            Spacer(Modifier.height(24.dp))
            if (canAuth) {
                Button(
                    onClick = { attempts++ },
                    modifier = Modifier.widthIn(min = 160.dp),
                ) {
                    Text(stringResource(R.string.fp_unlock))
                }
            } else {
                // Nothing on this device can authenticate (sensor removed, PIN
                // cleared in system settings…). Without this the app would be
                // permanently unusable, so the lock is dropped deliberately.
                TextButton(onClick = {
                    Preferences.setFingerprintLock(context, false)
                    AppLock.onDisabled()
                    onUnlocked()
                }) {
                    Text(stringResource(R.string.fp_emergency))
                }
            }
        }
    }
}
