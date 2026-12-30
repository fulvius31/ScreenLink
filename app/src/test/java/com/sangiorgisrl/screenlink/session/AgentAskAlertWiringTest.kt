package com.sangiorgisrl.screenlink.session

import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The one event that stops real work has to reach the user's lock screen.
 *
 * Whether it does is a wiring fact: routing `ApprovalRequest` somewhere else, posting the
 * alert on the service's silent channel, or reusing the finished-turn notification id are
 * all one-line changes that leave every behavioural test green - the agent still waits,
 * the transcript still shows the request, and the only difference is that nobody at home
 * knows about it. So this reads the wiring, the way [com.sangiorgisrl.screenlink.ui.screens.DetachGuardTest]
 * and [com.sangiorgisrl.screenlink.ui.screens.TerminalTabDestinationTest] do.
 */
class AgentAskAlertWiringTest {

    private val service: String by lazy {
        File(
            findRepoRoot(),
            "app/src/main/java/com/sangiorgisrl/screenlink/session/AgentSessionService.kt",
        ).readText()
    }

    private val chatViewModel: String by lazy {
        File(
            findRepoRoot(),
            "app/src/main/java/com/sangiorgisrl/screenlink/ui/viewmodel/AgentChatViewModel.kt",
        ).readText()
    }

    @Test
    fun `an unanswered request is raised and an answered one is taken back`() {
        assertTrue(
            service.contains("is AgentEvent.ApprovalRequest ->") &&
                service.contains("raiseAskAlert(event)"),
            "the event collector must route a request for an answer to the alert path",
        )
        assertTrue(
            service.contains("is AgentEvent.ApprovalResolved ->") &&
                service.contains("settleAskAlert(event)"),
            "the notification has to be withdrawn when the request is answered, here or on " +
                "the host - otherwise it keeps asking for an answer that has been given",
        )
        val settle = block(service, "private fun settleAskAlert(")
        assertNotNull(settle, "no settle path for an answered request")
        assertTrue(
            settle!!.contains("cancelAskAlert(this@AgentSessionService, sessionId)"),
            "settling must cancel the notification, not merely forget the request",
        )
    }

    /**
     * The ongoing service notification is IMPORTANCE_LOW and silent on purpose; an alert
     * posted on that channel would sit in the shade without a sound or a heads-up, which
     * is the bug this feature exists to avoid.
     */
    @Test
    fun `the ask alert is posted on its own, audible channel`() {
        // A region rather than a brace block: the importance sits in the NotificationChannel
        // constructor, before the .apply { } that carries the description, so a block scan
        // would land inside the wrong one.
        val at = service.indexOf("NotificationChannel(\n                ASK_CHANNEL_ID,")
        assertTrue(at > 0, "the ask channel is never created")
        val declaration = service.substring(at, minOf(at + 400, service.length))
        assertTrue(
            declaration.contains("IMPORTANCE_HIGH"),
            "an unanswered question holds the agent, so it gets the louder importance",
        )
        assertTrue(
            declaration.contains("agent_notification_channel_asks"),
            "the channel is named in the user's language, like every other string here",
        )
        val post = block(service, "private fun postAskAlert(")
        assertNotNull(post, "no ask notification to check")
        assertTrue(
            post!!.contains("NotificationCompat.Builder(this, ASK_CHANNEL_ID)"),
            "the ask alert must be built on the ask channel, not the silent service one",
        )
        assertTrue(
            !post.contains("NotificationCompat.Builder(this, CHANNEL_ID)"),
            "posting on the service channel would make the alert silent",
        )
    }

    @Test
    fun `one notification per session, and one per session for finished turns`() {
        // Two id spaces, so an agent that finishes a turn and then asks a question does
        // not erase one of the two, and two sessions never share an id.
        assertTrue(service.contains("askAlertIds.computeIfAbsent(sessionId)"))
        assertTrue(service.contains("nextAskAlertId.getAndIncrement()"))
        val post = block(service, "private fun postAskAlert(")!!
        assertTrue(post.contains("askAlertNotificationId(session.id)"))
        assertEquals(
            0,
            occurrences(post, "turnAlertNotificationId").size,
            "the ask alert must not reuse the finished-turn notification id",
        )
    }

    /**
     * Tapping a question notification has to open the transcript of THAT session, and the
     * answer has to be given there.
     *
     * No inline buttons: approving a command, granting a session-wide permission or
     * filling a form are decisions this app renders on purpose - the exact command, what
     * the grant would cover, the form's validation. A button in the shade would be a
     * second path to the same wire call, without any of that.
     */
    @Test
    fun `the notification opens the right transcript and answers nothing itself`() {
        val post = block(service, "private fun postAskAlert(")!!
        assertTrue(post.contains("agentSessionIntent(session)"), "the tap must open that session")
        val turn = block(service, "private fun postTurnAlert(")!!
        assertTrue(
            turn.contains("agentSessionIntent(session)"),
            "both agent notifications must share one tap path, or the two drift apart",
        )
        val intent = block(service, "private fun agentSessionIntent(")!!
        assertTrue(
            intent.contains("\"screenlink://agent/${'$'}{session.id}\".toUri()"),
            "the data URI is what keeps one session's notification from opening another's",
        )
        assertEquals(
            0,
            occurrences(post, "addAction(").size,
            "the shade must not become a second, unguarded way to answer an agent",
        )
    }

    /**
     * Nothing may leave a question notification standing that the user can no longer act
     * on through: opening the transcript dismisses it, and a runner that stopped watching
     * the session cannot update it.
     */
    @Test
    fun `the alert is withdrawn when the transcript is open or the runner stops`() {
        assertTrue(
            chatViewModel.contains("AgentSessionService.cancelAskAlert(appContext, sessionId)"),
            "reading the transcript answers the notification that pointed at it",
        )
        val cleanup = block(service, "private suspend fun cleanupOnce()")
        assertNotNull(cleanup, "no cleanup path to check")
        assertTrue(
            cleanup!!.contains("cancelAskAlert(this@AgentSessionService, sessionId)"),
            "a runner that stopped watching must not leave a question standing",
        )
    }

    @Test
    fun `the ask state belongs to one transport, and repeats are one alert`() {
        val raise = block(service, "private fun raiseAskAlert(")
        assertNotNull(raise, "no raise path for an incoming request")
        assertTrue(
            raise!!.contains("alreadyAlerted = alertedAsks"),
            "one request re-announced across a reconnect must not buzz twice",
        )
        assertTrue(
            raise.contains("viewed = store.viewedSession == sessionId"),
            "the same read-that-answers rule as the finished-turn alert: no heads-up for a " +
                "question already on the screen",
        )
        assertTrue(
            service.contains("private val pendingAsks = mutableSetOf<String>()") &&
                service.contains("private val alertedAsks = mutableSetOf<String>()"),
            "the pending/asked state must be per runner: a reconnect's still-open question " +
                "is a question that still needs answering",
        )
    }

    /**
     * Answering inside the app has to take the notification back at once. The runner also
     * settles it when the harness reports the request resolved, but waiting on that echo
     * leaves the question standing over the answer the user just gave - the one case where
     * the notification is guaranteed to be wrong.
     */
    @Test
    fun `every way of answering from the app withdraws the alert`() {
        for (send in listOf(
            "store.respondApproval(sessionId, approvalId, decision)",
            "store.respondUserInput(sessionId, approvalId, answers)",
            "store.respondForm(sessionId, approvalId, answers)",
            "store.cancelForm(sessionId, approvalId)",
        )) {
            assertTrue(
                chatViewModel.contains("$send\n                withdrawAskNotification()"),
                "$send must be followed by the withdrawal - and only after the send worked, " +
                    "because a failed answer leaves the harness waiting",
            )
        }
    }

    // ---- helpers -------------------------------------------------------------

    /** The brace-balanced body opened by the first occurrence of [marker]. */
    private fun block(source: String, marker: String): String? {
        val start = source.indexOf(marker)
        if (start < 0) return null
        val open = source.indexOf('{', start)
        if (open < 0) return null
        var depth = 0
        for (i in open..source.lastIndex) {
            when (source[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return source.substring(open + 1, i)
                }
            }
        }
        return null
    }

    private fun occurrences(source: String, needle: String): List<Int> {
        val out = mutableListOf<Int>()
        var at = source.indexOf(needle)
        while (at >= 0) {
            out += at
            at = source.indexOf(needle, at + needle.length)
        }
        return out
    }

    private fun findRepoRoot(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            if (File(dir, "app/src/main").isDirectory &&
                (File(dir, "settings.gradle.kts").isFile || File(dir, "settings.gradle").isFile)
            ) {
                return dir
            }
            dir = dir.parentFile
        }
        throw IllegalStateException("could not locate the repository root from ${File("").absolutePath}")
    }
}
