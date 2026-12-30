package com.sangiorgisrl.screenlink.ui.screens

import com.sangiorgisrl.screenlink.i18n.UiText
import com.sangiorgisrl.screenlink.ssh.ScreenSession
import com.sangiorgisrl.screenlink.ui.viewmodel.OverviewViewModel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * The launcher's GNU Screen half shows whatever the probe found, and the probe is another
 * view model's state. This mapping is the whole contract between them, so it is pinned
 * here: the panel must never show a session list that the probe did not read, and it must
 * not report a finished probe as still working - the row buttons are disabled while the
 * probe is busy, so a stale `busy` freezes a panel that has nothing left to wait for.
 *
 * The Overview probe is reused rather than reimplemented for the launcher, which is also
 * why host-key questions and the connection's saved credentials reach the launcher through
 * exactly one path.
 */
class TerminalLaunchProbeTest {

    @Test
    fun `no probe running shows no list`() {
        // The Screen half before a server is picked, and the shell half at any time: in
        // both cases there is no probe, and an empty Probe.Ready would draw "no GNU Screen
        // sessions on this server" about a server that was never asked.
        assertEquals(Probe.Idle, probeOf(null))
    }

    @Test
    fun `the three states the panel has to distinguish`() {
        assertEquals(Probe.Connecting, probeOf(OverviewViewModel.OverviewState.Loading))

        val failure = UiText.Literal("Connection refused")
        assertEquals(
            Probe.Failed(failure),
            probeOf(OverviewViewModel.OverviewState.Error(failure)),
        )

        val sessions = listOf(
            ScreenSession(socket = "1234.work", name = "work", state = "Detached"),
            ScreenSession(socket = "1240.backup", name = "backup", state = "Attached"),
        )
        assertEquals(
            Probe.Ready(hasScreen = true, sessions = sessions, busy = false),
            probeOf(
                OverviewViewModel.OverviewState.Connected(
                    hasScreen = true,
                    sessions = sessions,
                    fingerprint = "SHA256:aa:bb",
                    isBusy = false,
                )
            ),
        )
    }

    @Test
    fun `a server without GNU Screen is reported as itself`() {
        // The launcher's answer here is an explanation plus the plain shell, not an empty
        // session list: the two say opposite things about what the server can do.
        assertEquals(
            Probe.Ready(hasScreen = false, sessions = emptyList(), busy = false),
            probeOf(
                OverviewViewModel.OverviewState.Connected(
                    hasScreen = false,
                    sessions = emptyList(),
                    fingerprint = "SHA256:aa:bb",
                    isBusy = false,
                )
            ),
        )
    }

    @Test
    fun `a refresh in flight keeps the rows it is refreshing`() {
        // The sessions stay listed while a refresh is running, with the row actions held
        // off; dropping them to a spinner would make the list disappear under a tap.
        val sessions = listOf(ScreenSession(socket = "1234.work", name = "work", state = "Detached"))
        val probe = probeOf(
            OverviewViewModel.OverviewState.Connected(
                hasScreen = true,
                sessions = sessions,
                fingerprint = null,
                isBusy = true,
            )
        )
        assertEquals(Probe.Ready(hasScreen = true, sessions = sessions, busy = true), probe)
    }

    @Test
    fun `the probe's message is carried, not replaced`() {
        // A host-key question or a server error is the one message the user has to act on;
        // mapping it to a generic "could not connect" would hide which server and why.
        val hostKey = UiText.Resource(
            com.sangiorgisrl.screenlink.R.string.err_hostkey_changed,
            UiText.Literal("lab.sangiorgi.example"),
        )
        val probe = probeOf(OverviewViewModel.OverviewState.Error(hostKey))
        assertEquals(Probe.Failed(hostKey), probe)
        assertEquals(hostKey, (probe as Probe.Failed).message)
    }
}
