package com.sangiorgisrl.screenlink.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** How aggressively the app uses the VPN-safe SSH transport. */
enum class VpnSafeMode {
    /**
     * Wi-Fi: post-quantum KEX, no MSS clamp, normal-sized packets.
     * Mobile: curve25519, MSS clamp + small channel packets.
     */
    AUTO,

    /** MSS clamp + small channel packets on every network; post-quantum still on Wi-Fi if enabled. */
    ALWAYS,

    /** No MSS clamp, no small channel packets; post-quantum on Wi-Fi if enabled. */
    NEVER,
}

/**
 * The user's appearance choice. [SYSTEM] follows the phone; the other two pin
 * the palette regardless of the system setting, which is what a user wants when
 * the phone's schedule and the app's readability disagree.
 */
enum class ThemeMode {
    SYSTEM,
    LIGHT,
    DARK,
    ;

    /** Whether this choice means a dark palette, given the phone's current setting. */
    fun isDark(systemDark: Boolean): Boolean = when (this) {
        SYSTEM -> systemDark
        LIGHT -> false
        DARK -> true
    }
}

/**
 * The user's preferences that are not tied to a single connection.
 *
 * Deliberately a tiny SharedPreferences wrapper: the services read it at dial time,
 * so a change takes effect on the next connection without restarting anything.
 * [themeModeFlow] is the one exception - the theme has to change while the app is
 * on screen, so the Activity observes it instead of reading a value once.
 */
class SettingsStore(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    var vpnSafeMode: VpnSafeMode
        get() = VpnSafeMode.entries
            .firstOrNull { it.name == prefs.getString(KEY_VPN_SAFE_MODE, null) }
            ?: VpnSafeMode.AUTO
        set(value) = prefs.edit { putString(KEY_VPN_SAFE_MODE, value.name) }

    var postQuantumOnWifi: Boolean
        get() = prefs.getBoolean(KEY_POST_QUANTUM_ON_WIFI, true)
        set(value) = prefs.edit { putBoolean(KEY_POST_QUANTUM_ON_WIFI, value) }

    private val _themeMode = MutableStateFlow(readThemeMode())
    val themeModeFlow: StateFlow<ThemeMode> = _themeMode.asStateFlow()

    var themeMode: ThemeMode
        get() = _themeMode.value
        set(value) {
            prefs.edit { putString(KEY_THEME_MODE, value.name) }
            _themeMode.value = value
        }

    private fun readThemeMode(): ThemeMode =
        ThemeMode.entries.firstOrNull { it.name == prefs.getString(KEY_THEME_MODE, null) }
            ?: ThemeMode.SYSTEM

    companion object {
        private const val PREFS = "screenlink_settings"
        private const val KEY_VPN_SAFE_MODE = "vpn_safe_mode"
        private const val KEY_POST_QUANTUM_ON_WIFI = "post_quantum_on_wifi"
        private const val KEY_THEME_MODE = "theme_mode"
    }
}
