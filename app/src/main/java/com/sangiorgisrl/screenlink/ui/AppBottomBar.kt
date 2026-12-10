package com.sangiorgisrl.screenlink.ui

import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Computer
import androidx.compose.material.icons.outlined.SmartToy
import androidx.compose.material.icons.outlined.SwapVert
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBarDefaults
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.sangiorgisrl.screenlink.R
import com.sangiorgisrl.screenlink.agent.AgentSession
import com.sangiorgisrl.screenlink.agent.AgentSessionStatus
import com.sangiorgisrl.screenlink.session.LiveTerminalStore
import com.sangiorgisrl.screenlink.session.LiveTerminalStore.isLive
import com.sangiorgisrl.screenlink.transfer.TransferQueueView

/**
 * The screens the bottom bar keeps one tap away: the connection list, the shared
 * terminal, the copy queue and the agent hub. They are the app's long-lived
 * places - each one is backed by an app-scoped store, so switching to one never
 * loses what is running in another.
 *
 * [routeBase] is the first segment of the route as the navigation graph spells
 * it, which is what [destinationForRoute] compares against; [route] is what
 * tapping the item navigates to. They differ only for the agent hub, whose route
 * carries an optional connection id.
 */
enum class AppDestination(
    val routeBase: String,
    val route: String,
    @StringRes val labelRes: Int,
    val icon: ImageVector,
) {
    HOME(Routes.HOME, Routes.HOME, R.string.nav_home, Icons.Outlined.Computer),
    TERMINAL(Routes.TERMINAL_BASE, Routes.terminal(), R.string.nav_terminal, Icons.Outlined.Terminal),
    TRANSFERS(Routes.TRANSFERS, Routes.TRANSFERS, R.string.nav_transfers, Icons.Outlined.SwapVert),
    AGENTS(Routes.AGENTS_BASE, Routes.AGENTS, R.string.nav_agents, Icons.Outlined.SmartToy),
}

/**
 * Which bar item [route] belongs to, or null when the screen is not one of the
 * four.
 *
 * The route comes from the navigation graph, so it is the *pattern* rather than a
 * concrete destination. Two parts decide the answer, and both are needed:
 * - the first path segment, which is why [Routes.AGENTS_BASE] exists: a second
 *   literal would drift and silently un-highlight the item it should select;
 * - **no further segment**. The agent hub is `agents`, but its sub-screens hang
 *   off the same base (`agents/new?connectionId=…`, `agents/session/{sessionId}`)
 *   and neither is the hub: highlighting the hub under a transcript or a setup
 *   form would also make a tap on the item look like it should go back.
 */
fun destinationForRoute(route: String?): AppDestination? {
    val path = route?.substringBefore('?') ?: return null
    if (path.contains('/')) return null
    val base = path.substringBefore('{')
    return AppDestination.entries.firstOrNull { it.routeBase == base }
}

/**
 * What is alive behind each item, already reduced to what the badge draws. The
 * rules are plain functions of the app's own stores so they can be tested
 * without a device, and so the bar and the Home cards cannot disagree about what
 * "running" means.
 */
data class BottomBarActivity(
    val liveTerminals: Int = 0,
    val transfers: TransferQueueView.Badge =
        TransferQueueView.Badge(0, TransferQueueView.BadgeKind.None),
    val workingAgents: Int = 0,
    val agentsAwaitingApproval: Boolean = false,
)

/** Terminal tabs with a transport up (connecting counts: work has started). */
fun liveTerminalCount(tabs: List<LiveTerminalStore.Tab>): Int = tabs.count { it.state.isLive }

/**
 * Agent sessions doing (or about to do) work. Deliberately narrower than
 * [AgentSession.isLive]: an attached harness sitting in IDLE has nothing running,
 * and a badge that says "3 running" over three idle sessions trains the user to
 * ignore the one number that is meant to pull them back.
 */
fun workingAgentCount(sessions: List<AgentSession>): Int = sessions.count { it.isWorking }

/** A session parked on an approval is the one thing the user is asked to act on. */
fun agentsAwaitingApproval(sessions: List<AgentSession>): Boolean =
    sessions.any { it.status == AgentSessionStatus.WAITING_APPROVAL }

/**
 * The number drawn on a badge, floored like [TransferQueueView.badgeLabel]: the
 * cap keeps a runaway queue from widening the bar, while the spoken description
 * below still gives the exact count.
 */
private fun badgeLabel(count: Int): String? = when {
    count <= 0 -> null
    count > TransferQueueView.CAP -> "${TransferQueueView.CAP}+"
    else -> count.toString()
}

/**
 * The four destinations as a persistent **floating** bar: a pill lifted off the bottom
 * edge, with the window showing through around it, instead of a strip welded to the
 * screen. The items are still the library's [NavigationBarItem]s, so the expressive
 * part that actually matters - the pill that grows behind the selected icon, the
 * colour and label animation, the touch targets and the TalkBack grouping - is
 * Material 3's own code, not a repaint of it.
 *
 * There is no `FloatingNavigationBar` to call: checked against the published
 * material3 1.4.0 and 1.5.0 artifacts, the only `NavigationBar` is the full-width,
 * inset-painted one (1.5.0's `HorizontalFloatingToolbar` is an actions toolbar with a
 * FAB slot, and the docked/floating bars live in Navigation 3, still alpha). So this
 * container is built here from the same pieces [NavigationBar] itself is built from -
 * a Surface around a Row with `windowInsetsPadding` and the items - which is why the
 * item behaviour is identical.
 *
 * Insets, measured in `Scaffold.kt` (1.3.2): the content slot is padded by the
 * **measured height of the bottom bar**, not by that height *plus* the system inset.
 * The gap under the pill and the system-bar strip therefore become content padding
 * exactly once, and the screens inside still see the insets they were built for.
 */
@Composable
fun AppBottomBar(
    current: AppDestination,
    activity: BottomBarActivity,
    onSelect: (AppDestination) -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            // The inset source the standard bar uses, now as a gap *under* the pill
            // rather than a strip the bar paints over: the pill never sits under the
            // system navigation bar or a display cutout.
            .windowInsetsPadding(NavigationBarDefaults.windowInsets)
            // 12.dp, not a roomier margin: the items are weight-distributed, so every
            // dp here comes straight off the label width. With this margin the cells
            // stay within ~8dp of what the full-width bar gave them on a 360dp phone.
            .padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 12.dp),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Surface(
            // Same 720.dp column the screens themselves are measured into, so on a
            // tablet or in landscape the bar lines up with the content instead of
            // stretching to the window. On a phone the cap never binds.
            // Order matters, and this order is the one that works: widthIn first, then
            // fillMaxWidth. SizeNode.measure resolves a size modifier with
            // `incoming.constrain(target)`, whose new maximum is
            // `min(max(target.max, incoming.min), incoming.max)` - the **incoming**
            // maximum always wins. Written the other way round (`fillMaxWidth` first),
            // the fill has already raised that maximum to the whole window, so the cap
            // can never bind and the pill spans the screen on a tablet. Verified
            // against the constraints arithmetic in the shipped foundation artifact.
            modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth(),
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainer,
            contentColor = MaterialTheme.colorScheme.onSurface,
            tonalElevation = 3.dp,
            shadowElevation = 6.dp,
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp)
                    // The bar is one swipe group for TalkBack, as the library's own
                    // NavigationBar declares it.
                    .selectableGroup(),
                // The library's own item spacing: inventing a tighter one would buy
                // nothing and squeeze the labels.
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AppDestination.entries.forEach { item ->
                    val label = stringResource(item.labelRes)
                    val drawn: String?
                    val spoken: String
                    val badgeColor: Color
                    val badgeTextColor: Color
                    when (item) {
                        AppDestination.HOME -> {
                            drawn = null
                            spoken = label
                            badgeColor = MaterialTheme.colorScheme.primary
                            badgeTextColor = MaterialTheme.colorScheme.onPrimary
                        }
                        AppDestination.TERMINAL -> {
                            drawn = badgeLabel(activity.liveTerminals)
                            spoken = counted(label, R.plurals.nav_badge_running, activity.liveTerminals)
                            badgeColor = MaterialTheme.colorScheme.primary
                            badgeTextColor = MaterialTheme.colorScheme.onPrimary
                        }
                        AppDestination.TRANSFERS -> {
                            // The queue's own badge rule, so the bar and the Files screen
                            // promise the same thing about the same queue.
                            drawn = TransferQueueView.badgeLabel(activity.transfers)
                            spoken = transferDescription(activity.transfers)
                            val attention =
                                activity.transfers.kind == TransferQueueView.BadgeKind.Attention
                            badgeColor = if (attention) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.primary
                            }
                            badgeTextColor = if (attention) {
                                MaterialTheme.colorScheme.onError
                            } else {
                                MaterialTheme.colorScheme.onPrimary
                            }
                        }
                        AppDestination.AGENTS -> {
                            drawn = badgeLabel(activity.workingAgents)
                            spoken = counted(
                                label,
                                R.plurals.nav_badge_running,
                                activity.workingAgents,
                            )
                            badgeColor = if (activity.agentsAwaitingApproval) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.primary
                            }
                            badgeTextColor = if (activity.agentsAwaitingApproval) {
                                MaterialTheme.colorScheme.onError
                            } else {
                                MaterialTheme.colorScheme.onPrimary
                            }
                        }
                    }
                    NavigationBarItem(
                        selected = item == current,
                        onClick = { onSelect(item) },
                        icon = {
                            // The badge stays silent on purpose. What matters is dropped
                            // by the library anyway (see the label slot below), and the
                            // digit alone would read as a bare number: the counted
                            // sentence belongs to the item, not to a dot on a corner.
                            BadgedBox(
                                badge = {
                                    if (drawn != null) {
                                        Badge(
                                            containerColor = badgeColor,
                                            contentColor = badgeTextColor,
                                        ) { Text(drawn) }
                                    }
                                },
                            ) {
                                Icon(item.icon, contentDescription = spoken)
                            }
                        },
                        label = {
                            // The count rides on the label, not the icon. Verified in
                            // material3 1.3.2: NavigationBarItem's styledIcon wraps the
                            // icon slot in Modifier.clearAndSetSemantics {} whenever the
                            // item has a label, so whatever the icon claims - a badge
                            // digit, a spoken description - is deleted before TalkBack
                            // sees it and the item is announced from the label alone.
                            // The label keeps its visible text but speaks the counted
                            // description instead. maxLines=1 also stops a long
                            // translation from making the pill uneven: the four cells are
                            // weight-distributed, so a wrapped label changes the bar's
                            // height for one item only.
                            Text(
                                label,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.clearAndSetSemantics {
                                    contentDescription = spoken
                                },
                            )
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun counted(label: String, @PluralsRes plural: Int, count: Int): String =
    if (count <= 0) {
        label
    } else {
        "$label: ${pluralStringResource(plural, count, count)}"
    }

/** Reuses the transfer screen's own announcement so one queue is described one way. */
@Composable
private fun transferDescription(badge: TransferQueueView.Badge): String {
    if (badge.kind == TransferQueueView.BadgeKind.None) {
        return stringResource(R.string.files_open_transfers)
    }
    val detail = when (badge.kind) {
        TransferQueueView.BadgeKind.Active -> pluralStringResource(
            R.plurals.files_badge_active,
            badge.count,
            badge.count,
        )
        TransferQueueView.BadgeKind.Attention -> pluralStringResource(
            R.plurals.files_badge_failed,
            badge.count,
            badge.count,
        )
        TransferQueueView.BadgeKind.None -> ""
    }
    return stringResource(R.string.files_open_transfers_desc, detail)
}
