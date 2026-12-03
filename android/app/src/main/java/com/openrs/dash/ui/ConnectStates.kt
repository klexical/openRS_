package com.openrs.dash.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// ═══════════════════════════════════════════════════════════════════════════
// First run and "not connected" states (#773)
//
// One set of words for a link that is not live, one tappable row every tab shows in its own spot (the owner chose each
// tab's existing spot over a new row at the top, so nothing on a page moves when the link comes and goes), one hint after
// a failed connect, "—" for a peak with nothing recorded, and DRIVE's setup card until the first connection.
// ═══════════════════════════════════════════════════════════════════════════

/** Every word the not-connected states show (#773). Wording users see: the owner approves changes. */
object ConnectWords {
    const val NOT_CONNECTED = "Not connected · TAP TO CONNECT"
    const val NO_RESPONSE = "No response · TAP TO CONNECT"
    const val CONNECTING = "CONNECTING… · TAP TO CANCEL"
    const val CONNECTING_RECORDING = "CONNECTING… · RECORDING"
    const val RECONNECTING = "RECONNECTING…"
    const val SELECT_DEVICE = "SELECT A BLUETOOTH DEVICE"
    const val HINT_WIFI = "Is the phone on the adapter's Wi-Fi?"
    const val HINT_BLUETOOTH = "Is Bluetooth on and the adapter powered?"
    /** A line of text where a live reading or a tab's own content would be (not tappable: the row is). */
    const val NOT_CONNECTED_SHORT = "NOT CONNECTED"
    /** A peak with nothing recorded this session. */
    const val NO_PEAK = "—"
}

enum class ConnectAction { CONNECT, CANCEL, NONE }

/** What the shared row says and does for one link state. */
data class ConnectRowSpec(
    val text: String,
    /** The one line under a failed connect, by connection method; null otherwise. */
    val hint: String?,
    val action: ConnectAction,
    val clickLabel: String?,
    /** Accent tint: the row is the call to action (connect), not a state (connecting, reconnecting). */
    val accent: Boolean,
)

/** The hint after a failed connect: what to check for the connection method in use ("WIFI" / "BLUETOOTH"). */
fun failedConnectHint(connectionMethod: String): String =
    if (connectionMethod == "BLUETOOTH") ConnectWords.HINT_BLUETOOTH else ConnectWords.HINT_WIFI

/**
 * The shared row for [link]; null while live. [setupProblem] is [com.openrs.dash.service.ConnectionSetup.problem]: with
 * nothing to connect to (Bluetooth, no device saved) the row opens Settings instead of starting nothing (#234).
 */
fun connectRowSpec(link: LinkUi, connectionMethod: String, cancelable: Boolean, setupProblem: String?): ConnectRowSpec? =
    when {
        link == LinkUi.LIVE -> null
        setupProblem != null && (link == LinkUi.OFFLINE || link == LinkUi.FAILED) ->
            ConnectRowSpec(ConnectWords.SELECT_DEVICE, null, ConnectAction.CONNECT, "Open Settings to choose a Bluetooth device", accent = true)
        link == LinkUi.OFFLINE ->
            ConnectRowSpec(ConnectWords.NOT_CONNECTED, null, ConnectAction.CONNECT, "Connect to the adapter", accent = true)
        link == LinkUi.FAILED ->
            ConnectRowSpec(ConnectWords.NO_RESPONSE, failedConnectHint(connectionMethod), ConnectAction.CONNECT,
                "Connect to the adapter", accent = true)
        // While a drive is recording the attempt can't be cancelled (it would stop the service the drive runs under)
        link == LinkUi.CONNECTING && cancelable ->
            ConnectRowSpec(ConnectWords.CONNECTING, null, ConnectAction.CANCEL, "Cancel the connection attempt", accent = false)
        link == LinkUi.CONNECTING -> ConnectRowSpec(ConnectWords.CONNECTING_RECORDING, null, ConnectAction.NONE, null, accent = false)
        else -> ConnectRowSpec(ConnectWords.RECONNECTING, null, ConnectAction.NONE, null, accent = false)
    }

/** "PEAK 6420", or "PEAK —" while nothing above zero has been recorded this session (#773). */
fun peakCaption(peak: Double, format: (Double) -> String): String =
    "PEAK " + (if (peak > 0.0) format(peak) else ConnectWords.NO_PEAK)

/** The link and its actions, handed to each tab that shows the shared row. */
@Immutable
data class LinkControl(
    val link: LinkUi,
    val connectionMethod: String,
    val cancelable: Boolean,
    val setupProblem: String?,
    val onConnect: () -> Unit,
    val onCancel: () -> Unit,
) {
    val spec: ConnectRowSpec? get() = connectRowSpec(link, connectionMethod, cancelable, setupProblem)

    companion object {
        /** Previews and tests: offline, nothing wired. */
        val OFFLINE = LinkControl(LinkUi.OFFLINE, "WIFI", cancelable = true, setupProblem = null, onConnect = {}, onCancel = {})
    }
}

/**
 * The shared not-connected row (#773): the same fixed 48 dp on every tab, the whole row the action. A failed connect
 * adds its hint as a second line inside the same 48 dp; at large font sizes the two lines are drawn smaller to fit
 * rather than growing the row.
 */
@Composable fun ConnectRow(spec: ConnectRowSpec, onConnect: () -> Unit, onCancel: () -> Unit, modifier: Modifier = Modifier) {
    val accent = LocalThemeAccent.current
    val shape = RoundedCornerShape(12.dp)
    val onClick: (() -> Unit)? = when (spec.action) {
        ConnectAction.CONNECT -> onConnect
        ConnectAction.CANCEL -> onCancel
        ConnectAction.NONE -> null
    }
    Row(
        modifier.fillMaxWidth().height(48.dp)
            .background(InstrumentFill, shape)
            .then(if (spec.accent) Modifier.background(accent.copy(alpha = if (isDayModeNow()) 0.14f else 0.12f), shape) else Modifier)
            .border(1.dp, if (spec.accent) accent.copy(alpha = borderAlpha(0.7f)) else Brd.copy(alpha = borderAlpha(0.6f)), shape)
            .then(if (onClick != null) Modifier.clickable(onClickLabel = spec.clickLabel) { onClick() } else Modifier)
            .padding(horizontal = 14.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Column(Modifier.shrinkToFit(fitHeight = true), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                spec.text, color = if (spec.accent) actionInk(accent) else Mid, fontFamily = RajdhaniFamily,
                fontWeight = FontWeight.Bold, fontSize = 17.sp, lineHeight = 20.sp, letterSpacing = 1.sp,
                maxLines = 1, softWrap = false,
            )
            if (spec.hint != null) Text(
                spec.hint, color = textColor(Frost), fontFamily = JetBrainsMonoFamily, fontSize = 10.sp,
                lineHeight = 13.sp, letterSpacing = 0.1.sp, maxLines = 1, softWrap = false,
            )
        }
    }
}

@Composable fun ConnectRow(control: LinkControl, modifier: Modifier = Modifier) {
    control.spec?.let { ConnectRow(it, control.onConnect, control.onCancel, modifier) }
}

// ── First run ────────────────────────────────────────────────────────────────

/** DRIVE's setup card (#773): shown until the first live connection, never in demo mode. */
object FirstRun {
    /**
     * Whether setup is done. [stored] is the saved flag, null before this build first ran: an install that has already
     * run an earlier version (it has a last-seen version) counts as set up, so updating never brings the card back.
     */
    fun setupDone(stored: Boolean?, lastSeenVersion: String): Boolean = stored ?: lastSeenVersion.isNotEmpty()

    fun showSetupCard(setupDone: Boolean, link: LinkUi, demoActive: Boolean): Boolean =
        !setupDone && !demoActive && link != LinkUi.LIVE

    /** The card's three steps as (title, text), for the saved adapter and connection method. Wording users see. */
    fun steps(connectionMethod: String, adapterType: String): List<Pair<String, String>> {
        val adapter = if (adapterType == "MEATPI_PRO") "MeatPi Pro (S3)" else "MeatPi USB (C3)"
        val link = if (connectionMethod == "BLUETOOTH")
            "BLUETOOTH" to "Choose your adapter in Settings › CONNECTION › BLUETOOTH DEVICE."
        else
            "WI-FI" to "Join the adapter's Wi-Fi network in Android's Wi-Fi settings."
        return listOf(
            "ADAPTER" to "Plug the adapter into the car's OBD port. Settings is set to $adapter.",
            link,
            "CONNECT" to "Tap ${ConnectWords.NOT_CONNECTED} above.",
        )
    }

    const val TITLE = "SET UP YOUR ADAPTER"
    const val SETTINGS_ACTION = "OPEN CONNECTION SETTINGS"
}

/** The three-step setup card; its button opens Settings on CONNECTION. */
@Composable fun SetupCard(connectionMethod: String, adapterType: String, onOpenSettings: () -> Unit, modifier: Modifier = Modifier) {
    val accent = LocalThemeAccent.current
    Column(modifier.fillMaxWidth().instrumentSurface().padding(horizontal = 14.dp, vertical = 14.dp)) {
        Text(
            FirstRun.TITLE, color = textColor(Frost), fontFamily = RajdhaniFamily, fontWeight = FontWeight.Bold,
            fontSize = 17.sp, letterSpacing = 0.5.sp, modifier = Modifier.semantics { heading() },
        )
        FirstRun.steps(connectionMethod, adapterType).forEachIndexed { i, (title, text) ->
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.Top) {
                // The step number is a mark, not a control: neutral, the paint accent stays on the button (#781)
                Box(
                    Modifier.size(24.dp).background(Surf3, CircleShape).border(1.dp, Brd.copy(alpha = borderAlpha(0.8f)), CircleShape),
                    contentAlignment = Alignment.Center,
                ) { Text("${i + 1}", color = textColor(Frost), fontFamily = RajdhaniFamily, fontWeight = FontWeight.Bold, fontSize = 13.sp) }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    InstrumentLabel(title)
                    Text(text, color = textColor(Frost), fontFamily = JetBrainsMonoFamily, fontSize = 12.sp, lineHeight = 17.sp,
                        modifier = Modifier.padding(top = 2.dp))
                }
            }
        }
        Spacer(Modifier.height(14.dp))
        Box(
            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .background(accent.copy(alpha = if (isDayModeNow()) 0.14f else 0.12f), RoundedCornerShape(10.dp))
                .border(1.dp, accent.copy(alpha = borderAlpha(0.7f)), RoundedCornerShape(10.dp))
                .clickable(onClickLabel = "Open connection settings") { onOpenSettings() },
            contentAlignment = Alignment.Center,
        ) {
            Text(FirstRun.SETTINGS_ACTION, color = actionInk(accent), fontFamily = RajdhaniFamily, fontWeight = FontWeight.Bold,
                fontSize = 15.sp, letterSpacing = 1.sp, modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
        }
    }
}

// ── Permissions asked when first needed, with one line of why ──────────────────

/** The one line shown before Android's own prompt (#773). Wording users see. */
object PermissionReasons {
    const val NOTIFICATIONS = "openRS_ shows the adapter connection, and any drive it is recording, as a notification."
    const val LOCATION = "openRS_ uses your location to record this drive's route for the TRIP map and exports."

    /** Explain once, the first time the permission is needed and not granted; after that Android's prompt alone. */
    fun shouldExplain(granted: Boolean, explainedBefore: Boolean): Boolean = !granted && !explainedBefore
}

@Composable fun PermissionReasonDialog(text: String, onContinue: () -> Unit, onNotNow: () -> Unit) {
    AlertDialog(
        onDismissRequest = onNotNow,
        containerColor = Surf2,
        text = { Text(text, color = textColor(Frost), fontFamily = JetBrainsMonoFamily, fontSize = 13.sp, lineHeight = 18.sp) },
        confirmButton = {
            TextButton(onClick = onContinue) {
                Text("CONTINUE", color = actionInk(LocalThemeAccent.current), fontFamily = RajdhaniFamily, fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onNotNow) { Text("NOT NOW", color = Mid, fontFamily = RajdhaniFamily, fontWeight = FontWeight.Bold) }
        },
    )
}
