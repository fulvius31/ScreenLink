package com.sangiorgisrl.screenlink.ssh

import java.util.concurrent.ConcurrentHashMap

/**
 * The banner question, asked of a dial that went quiet - once PER FAILED ATTEMPT.
 *
 * [BannerProbe] answers the question that separates the stalls a dial can hit - a server
 * slow to START a session, a path that eats the session before the host ever speaks, and
 * a host that answers instantly while the handshake still dies (the key-exchange shape).
 * Caching the answer across a whole outage sounds cheap and is a lie: the network moved
 * between attempts, and one early measurement then rewrites every later failure message
 * with words that no longer describe anything. Every failed attempt gets a fresh ask;
 * the answer only ever feeds the NEXT dial's window, and only when it says the server
 * was actually slow.
 */
class BannerRecord(
    private val probe: BannerProbe = BannerProbe(),
) {

    /**
     * The last answer per key (a tab id, an agent session id): **-1** means the port
     * accepted the connection and stayed silent, any other value is how many
     * milliseconds the SSH identification line took. Kept only so a measured-slow server
     * can size the next handshake window; each failed attempt re-asks.
     */
    private val lastLatencyMs = ConcurrentHashMap<String, Long>()

    /** Ask [host]:[port] what it does, now, and remember this attempt's answer. */
    fun probe(key: String, host: String, port: Int): Long {
        val latency = probe.probe(host, port).bannerLatencyMs ?: NO_BANNER
        lastLatencyMs[key] = latency
        return latency
    }

    /** This attempt's answer for [key], or null when nothing has been asked yet. */
    fun last(key: String): Long? = lastLatencyMs[key]

    /** The transport worked: history is history, and the next outage gets asked afresh. */
    fun clear(key: String) {
        lastLatencyMs.remove(key)
    }

    private companion object {
        /** The probe asked, and the host never answered. */
        const val NO_BANNER = -1L
    }
}
