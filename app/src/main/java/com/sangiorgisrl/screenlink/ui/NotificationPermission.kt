package com.sangiorgisrl.screenlink.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.core.content.edit

/**
 * When the notification permission should be asked for.
 *
 * The app used to ask on first launch, before any session existed - the classic
 * "permission with no context" pattern, which users refuse and then wonder why
 * their background session is silent. The rule here is: ask once, on the first
 * session screen, where the notification has an obvious purpose. Pure so the
 * decision is testable without a device.
 */
object NotificationPermissionPolicy {

    fun shouldAsk(sdkInt: Int, granted: Boolean, askedBefore: Boolean): Boolean =
        sdkInt >= 33 && !granted && !askedBefore
}

private const val PREFS = "screenlink_notifications"
private const val KEY_ASKED = "asked"

/**
 * Mount on a session screen (terminal or agent transcript). It asks at most once
 * per install, and only when Android actually has a runtime permission to ask for.
 */
@Composable
fun RequestNotificationsForSession() {
    if (Build.VERSION.SDK_INT < 33) return
    val context = LocalContext.current
    val prefs = remember(context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }
    val granted = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.POST_NOTIFICATIONS,
    ) == PackageManager.PERMISSION_GRANTED
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        // Best-effort: a refusal still leaves the session running in the service;
        // the permission is only the control surface in the shade.
        prefs.edit { putBoolean(KEY_ASKED, true) }
    }
    LaunchedEffect(Unit) {
        if (NotificationPermissionPolicy.shouldAsk(
                Build.VERSION.SDK_INT,
                granted,
                prefs.getBoolean(KEY_ASKED, false),
            )
        ) {
            launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}
