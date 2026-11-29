package com.openrs.dash

import com.openrs.dash.can.ObdConstants
import com.openrs.dash.can.SlcanConnection
import com.openrs.dash.can.SlcanTransport
import com.openrs.dash.data.ObdMerge
import com.openrs.dash.data.VehicleState
import com.openrs.dash.diagnostics.DiagnosticLogger
import com.openrs.dash.diagnostics.DiagnosticReportBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * #633: the BCM poller's AWD reads and the extended-session poller's RDU read both go to the AWD module (0x703). With a
 * reply slower than ~100 ms, one poller wrote while the other's read was still waiting; the module's ledger then held two
 * requests for different DIDs, charged the rejection to neither, both lapsed, and no AWD rejection was attributed for the
 * rest of the connection. Real SlcanConnection on the virtual clock against a fake AWD module that rejects every Mode 22
 * read with NRC 0x31 after [Ecu.latencyMs]; the real DiagnosticReportBuilder detail JSON reads the result. SYNTHETIC
 * replies, counts only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AwdPollerOverlapTest {
    private class Ecu(private val scope: CoroutineScope, private val latencyMs: Long) : SlcanTransport {
        private val lines = Channel<String>(Channel.UNLIMITED)
        val writes = mutableListOf<String>()
        override suspend fun open() { scope.launch { lines.send("t09080000C1FF617D0000") } }
        override suspend fun readLine(): String? = lines.receive()
        override suspend fun writeLine(frame: String) {
            writes += frame
            val reply = when {
                frame.equals(ObdConstants.EXT_SESSION_AWD, true) -> "t70B8065003003201F400"
                frame.startsWith("t70380322", true) -> "t70B8037F223100000000"
                else -> null
            } ?: return
            scope.launch { delay(latencyMs); lines.send(reply) }
        }
        override fun close() { lines.close() }
        override val label = "fake-ecu"
        override val stockFirmwareLabel = "fake-ecu"
    }

    @Before fun session() { DiagnosticLogger.sessionStart("test", 0, prefs = null) }

    private fun TestScope.run(ms: Long, latencyMs: Long): Ecu {
        val ecu = Ecu(backgroundScope, latencyMs)
        val state = MutableStateFlow(VehicleState(isConnected = true))
        val conn = SlcanConnection(transportFactory = { ecu }, maxRetries = 1,
            ioDispatcher = StandardTestDispatcher(testScheduler), debugSink = {}, clock = { testScheduler.currentTime })
        backgroundScope.launch { conn.connectHybrid({ obd -> state.value = ObdMerge.merge(state.value, obd) }, { state.value }).collect {} }
        advanceTimeBy(ms)
        return ecu
    }

    /** AWD rows of the export's DID inventory: DID → (sent, nrcAttributed). */
    private fun awdRows(): Map<String, Pair<Int, Int>> {
        val rows = JSONObject(DiagnosticReportBuilder.buildDetailJson("t")).getJSONObject("didInventory").getJSONArray("rows")
        return (0 until rows.length()).map { rows.getJSONObject(it) }.filter { it.getString("module") == "AWD" }
            .associate { it.getString("did") to (it.getInt("sent") to it.getInt("nrcAttributed")) }
    }

    private fun TestScope.everyRejectionAttributed(latencyMs: Long) {
        // 600 s: about 17 BCM AWD sweeps and 10 extended-session RDU reads; on the old code the pollers first clash a few
        // minutes in, and nothing is attributed after it. The last write's reply lands before the end
        val ecu = run(600_000L, latencyMs)
        val rows = awdRows()
        val rdu = ObdConstants.extractDid(ObdConstants.AWD_QUERY_RDU_STATUS)!!
        assertTrue("both pollers read the AWD module", rows.containsKey("%04X".format(rdu)) && rows.size > 1)
        assertTrue("the RDU read went out more than once", ecu.writes.count { it == ObdConstants.AWD_QUERY_RDU_STATUS } >= 2)
        rows.forEach { (did, c) -> assertEquals("AWD 0x$did: every rejection charged to it ($latencyMs ms replies)", c.first, c.second) }
    }

    @Test fun `with 150 ms replies every AWD rejection is charged to its DID for the whole connection`() = runTest {
        everyRejectionAttributed(150L)
    }

    @Test fun `with 280 ms replies every AWD rejection is charged to its DID for the whole connection`() = runTest {
        everyRejectionAttributed(280L)
    }
}
