package com.sangiorgisrl.screenlink.diagnostics

import android.content.Context
import android.os.Build
import com.sangiorgisrl.screenlink.net.Connectivity
import com.sangiorgisrl.screenlink.settings.SettingsStore
import java.util.Locale

/**
 * Everything a support report needs, and nothing that could leak a secret.
 *
 * The app's honesty rule applies here too: the report says exactly what was
 * collected and what was deliberately left out. There is no account, no device
 * identifier, no connection list and no transcript text.
 */
data class DiagnosticsFacts(
    val appName: String,
    val versionName: String,
    val versionCode: Long,
    val androidRelease: String,
    val sdkInt: Int,
    val manufacturer: String,
    val model: String,
    val locale: String,
    val themeMode: String,
    val vpnSafeMode: String,
    val postQuantumOnWifi: Boolean,
    val network: String,
    val lastCrash: String?,
)

object Diagnostics {

    /** The report body. Pure, so the format is unit-tested instead of eyeballed. */
    fun format(facts: DiagnosticsFacts): String = buildString {
        appendLine("ScreenLink diagnostics")
        appendLine("App: ${facts.appName} ${facts.versionName} (${facts.versionCode})")
        appendLine("Android: ${facts.androidRelease} (SDK ${facts.sdkInt})")
        appendLine("Device: ${facts.manufacturer} ${facts.model}")
        appendLine("Locale: ${facts.locale}")
        appendLine("Theme: ${facts.themeMode}")
        appendLine(
            "Network-aware SSH: ${facts.vpnSafeMode}, post-quantum on Wi-Fi: " +
                if (facts.postQuantumOnWifi) "on" else "off",
        )
        appendLine("Network: ${facts.network}")
        if (facts.lastCrash == null) {
            appendLine("Last crash: none recorded")
        } else {
            appendLine("Last crash:")
            appendLine(facts.lastCrash)
        }
        appendLine()
        append("No passwords, SSH keys or transcript text are included.")
    }

    fun collect(context: Context, settings: SettingsStore, connectivity: Connectivity): String {
        val packageInfo = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0)
        }.getOrNull()
        val versionName = packageInfo?.versionName ?: "?"
        val versionCode = when {
            packageInfo == null -> 0L
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P -> packageInfo.longVersionCode
            else -> @Suppress("DEPRECATION") packageInfo.versionCode.toLong()
        }
        val appName = runCatching {
            context.packageManager.getApplicationLabel(context.applicationInfo).toString()
        }.getOrDefault(context.packageName)
        return format(
            DiagnosticsFacts(
                appName = appName,
                versionName = versionName,
                versionCode = versionCode,
                androidRelease = Build.VERSION.RELEASE ?: "?",
                sdkInt = Build.VERSION.SDK_INT,
                manufacturer = Build.MANUFACTURER ?: "?",
                model = Build.MODEL ?: "?",
                locale = context.resources.configuration.locales
                    .takeIf { it.size() > 0 }
                    ?.get(0)
                    ?.toLanguageTag()
                    ?: Locale.getDefault().toLanguageTag(),
                themeMode = settings.themeMode.name,
                vpnSafeMode = settings.vpnSafeMode.name,
                postQuantumOnWifi = settings.postQuantumOnWifi,
                network = describeNetwork(connectivity),
                lastCrash = CrashLogger.read(context),
            ),
        )
    }

    /**
     * The network in the same terms the app's diagnostics use. Pure so it can be
     * tested, and read from the ONE network reader ([ConnectivityMonitor]) rather
     * than opening a second answer to "what network is this?".
     */
    fun describeNetwork(connectivity: Connectivity): String {
        val base = when {
            connectivity.defaultPath == null -> "none"
            connectivity.viaVpn && connectivity.hasWifi -> "VPN over Wi-Fi"
            connectivity.viaVpn && connectivity.hasCellular -> "VPN over mobile"
            connectivity.viaVpn -> "VPN"
            connectivity.hasWifi -> "Wi-Fi"
            connectivity.hasCellular -> "mobile"
            else -> "other"
        }
        return if (connectivity.backgroundDataRestricted) {
            "$base (background data restricted)"
        } else {
            base
        }
    }
}
