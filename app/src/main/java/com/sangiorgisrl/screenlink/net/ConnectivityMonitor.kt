package com.sangiorgisrl.screenlink.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The one place the app asks Android which networks the phone has.
 *
 * It publishes a [Connectivity] reading - the set of network handles, the default one, and
 * whether that default is a VPN - and nothing else, because deciding anything here would
 * put policy where it cannot be tested. [NetworkPath] reads those values and owns the rules.
 *
 * The networks are ACCUMULATED from callbacks rather than enumerated: `allNetworks` is
 * deprecated, and a listener already sees every network come and go, so the set it builds
 * is the same set with no polling. Registration also delivers the currently available
 * networks, so the reading is complete a few milliseconds after [start] - long before any
 * transport could have ended. A caller that reads the empty reading in between parks its
 * tab, and the first real reading dials it again; nothing is lost either way.
 *
 * Two listeners are registered on purpose:
 *
 * - the DEFAULT callback, which is how a handover to a new network is seen;
 * - the ALL-networks callback, which is how a network appearing or disappearing is seen
 *   even when the default does not change - the case that matters for a VPN, whose network
 *   often stays the default across a Wi-Fi/cellular switch while every tunnel underneath it
 *   has just become unreachable.
 *
 * A VPN is recognised with `TRANSPORT_VPN`, the public way to see one.
 */
class ConnectivityMonitor(context: Context) {

    private val manager: ConnectivityManager? =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE)
            as? ConnectivityManager

    private val registered = AtomicBoolean(false)
    private var defaultRegistered = false
    private var allRegistered = false

    /**
     * handle -> what Android says about that network, kept until the network is lost. A
     * null value means the network was seen but could not be read: its handle still counts
     * as a path, nothing else is claimed about it.
     */
    private val seen = mutableMapOf<Long, NetworkCapabilities?>()

    private val _current = MutableStateFlow(Connectivity.offline)

    /** The phone's current network path. Collect this, or read [snapshot] at a decision point. */
    val current: StateFlow<Connectivity> = _current.asStateFlow()

    /**
     * A plain read rather than a flow value: a caller that opens a transport (a browse
     * session, an overview tunnel) wants the path AT THAT MOMENT to compare later, and has
     * no use for the updates in between.
     *
     * It reads again instead of handing back the flow value because one part of the reading
     * - whether this phone lets the app use mobile data in the background - changes with a
     * Settings switch that fires no network callback at all. A diagnosis built on the last
     * event would happily blame the VPN for a data restriction the user turned off minutes
     * ago.
     */
    fun snapshot(): Connectivity = read()

    fun start() {
        val manager = manager ?: return
        if (!registered.compareAndSet(false, true)) return
        // Each listener is tracked separately: the default listener alone still reports a
        // handover (only "a network appeared/disappeared under an unchanged default" would
        // be missed), which is far better than no monitoring at all.
        defaultRegistered = runCatching {
            manager.registerDefaultNetworkCallback(defaultCallback)
        }.isSuccess
        allRegistered = runCatching {
            // A request with no requirements matches every network, which is what the
            // accumulated set needs: a LAN-only network the server sits on is just as much
            // a path as one the framework happens to call INTERNET.
            manager.registerNetworkCallback(anyNetworkRequest(), allCallback)
        }.onFailure {
            // Some builds reject the bare request; the INTERNET-capability request is the
            // narrower version of the same question.
            runCatching {
                manager.registerNetworkCallback(
                    NetworkRequest.Builder()
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .build(),
                    allCallback,
                )
            }
        }.isSuccess
        publish()
    }

    fun stop() {
        if (!registered.compareAndSet(true, false)) return
        val manager = manager
        if (defaultRegistered) runCatching { manager?.unregisterNetworkCallback(defaultCallback) }
        if (allRegistered) runCatching { manager?.unregisterNetworkCallback(allCallback) }
        defaultRegistered = false
        allRegistered = false
        synchronized(seen) { seen.clear() }
    }

    private fun anyNetworkRequest(): NetworkRequest = NetworkRequest.Builder().build()

    private val defaultCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            // Remembered here too: this listener can see the VPN network before the other
            // one does, and `viaVpn` is read from what is known about the default.
            remember(network, capabilitiesOf(network))
            publish()
        }

        override fun onLost(network: Network) = publish()

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            remember(network, capabilities)
            publish()
        }
    }

    private val allCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            remember(network, capabilitiesOf(network))
            publish()
        }

        override fun onLost(network: Network) {
            forget(network)
            publish()
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            remember(network, capabilities)
            publish()
        }
    }

    private fun capabilitiesOf(network: Network): NetworkCapabilities? =
        runCatching { manager?.getNetworkCapabilities(network) }.getOrNull()

    private fun remember(network: Network, capabilities: NetworkCapabilities?) {
        val handle = network.getNetworkHandle()
        synchronized(seen) {
            if (capabilities == null && seen.containsKey(handle)) return
            seen[handle] = capabilities
        }
    }

    private fun forget(network: Network) {
        synchronized(seen) { seen.remove(network.getNetworkHandle()) }
    }

    private fun publish() {
        val next = read()
        if (next != _current.value) _current.value = next
    }

    private fun read(): Connectivity {
        val manager = manager ?: return Connectivity.offline
        val paths: Set<Long> = synchronized(seen) { seen.keys.toSet() }
        if (paths.isEmpty()) return Connectivity.offline
        // The default is asked for when reading, not remembered from a callback: it is the
        // freshest answer, and the only handle `moved` needs.
        val active = runCatching { manager.activeNetwork }.getOrNull()
        val defaultPath = active?.getNetworkHandle()
        // Capabilities usually arrive with the callbacks, but the default is the one thing
        // the wording below asserts about, so a missing reading is fetched rather than
        // guessed: claiming "no VPN tunnel is up" when one is would send the user hunting
        // through settings that were never the problem.
        val defaultCapabilities = defaultPath?.let { handle ->
            synchronized(seen) { seen[handle] } ?: active?.let { network ->
                capabilitiesOf(network).also { caps ->
                    if (caps != null) synchronized(seen) { seen[handle] = caps }
                }
            }
        }
        val viaVpn = isVpn(defaultCapabilities)
        // A VPN anywhere is worth reporting beside the one the app rides: a tunnel that is
        // up while this app is not riding it is a per-app VPN list or a split tunnel, and
        // the timeout wording has to tell those two apart.
        val hasVpnPath = viaVpn || synchronized(seen) { seen.values.any { isVpn(it) } }
        // TRANSPORT_VPN is only reportable from a capability reading, so a phone whose
        // readings all failed says "unknown" rather than "no tunnel".
        val capsKnown = synchronized(seen) { seen.values.any { it != null } }
        // Per-app, mobile-only, and changed by a Settings switch that sends no callback: a
        // phone that restricts this app's background mobile data drops its packets instead of
        // refusing them, so a reconnect dialled off-screen times out while every other app on
        // the phone reaches the same address.
        val backgroundDataRestricted = runCatching {
            manager.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED
        }.getOrDefault(false)
        // The VPN network itself only reports TRANSPORT_VPN; the physical networks
        // are the ones that say Wi-Fi or cellular. A phone with both present is
        // treated as Wi-Fi (the default physical path), and "Always VPN-safe" covers
        // the rare case where the tunnel rides cellular anyway.
        val hasWifi = synchronized(seen) {
            seen.values.any { it?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
        }
        val hasCellular = synchronized(seen) {
            seen.values.any { it?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true }
        }
        return Connectivity(
            paths = paths,
            defaultPath = defaultPath,
            viaVpn = viaVpn,
            hasVpnPath = hasVpnPath,
            capsKnown = capsKnown,
            backgroundDataRestricted = backgroundDataRestricted,
            hasWifi = hasWifi,
            hasCellular = hasCellular,
        )
    }

    private fun isVpn(capabilities: NetworkCapabilities?): Boolean =
        capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
}
