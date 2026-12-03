package com.openrs.dash

import com.openrs.dash.can.Mode22
import com.openrs.dash.can.RawReply
import com.openrs.dash.data.DtcResult
import com.openrs.dash.data.DtcScanResult
import com.openrs.dash.data.DtcStatus
import com.openrs.dash.data.ModuleScanStatus
import com.openrs.dash.diagnostics.ResearchDepth
import com.openrs.dash.diagnostics.ResearchPlan
import com.openrs.dash.diagnostics.ResearchRun
import com.openrs.dash.diagnostics.ResearchRun.End
import com.openrs.dash.diagnostics.ResearchRun.Refusal
import com.openrs.dash.diagnostics.ResearchRun.Status
import com.openrs.dash.diagnostics.ResearchTarget
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The research run's rules (#708, the owner's): read-only Mode 22 questions, only while the car stands still, a stop
 * before the next question, a fault-code scan before and after, and a module the app has never heard from is asked one
 * identification read and no more unless it answers. The production [ResearchRun] against a scripted car.
 */
class ResearchRunTest {

    private fun target(module: String, req: Int, first: Boolean, vararg dids: Int) =
        ResearchTarget(module, module, req, firstContact = first, confirmed = true, dids = listOf(ResearchPlan.IDENT_DID) + dids.toList())

    private class Car(
        /** Response IDs that answer: a positive reply to every read. */
        val answering: Set<Int>,
        var moving: Boolean? = false,
    ) {
        val frames = mutableListOf<String>()
        var scans = 0
        var codes: List<List<DtcResult>> = listOf(emptyList(), emptyList())
        var afterRead: (Int) -> Unit = {}
        var failAtRead: Int? = null

        val io = ResearchRun.Io(
            sendRawQuery = { responseId, frame, _ ->
                frames += frame
                if (failAtRead == frames.size) throw java.io.IOException("link closed")
                afterRead(frames.size)
                val did = Mode22.request(frame)!!.second
                if (responseId in answering) RawReply.Frame(byteArrayOf(0x04, 0x62, (did shr 8).toByte(), did.toByte(), 0x01)) else null
            },
            scanFaultCodes = { DtcScanResult(codes[scans++], mapOf("PCM" to ModuleScanStatus.OK)) },
            stationary = { moving?.let { !it } },
            sessionStartMs = { 5L },
        )
    }

    private val pcm = target("PCM", 0x7E0, false, 0x0101, 0x0102)
    private val ipc = target("IPC", 0x720, true, 0x0201, 0x0202)
    private fun code(c: String) = DtcResult(module = "PCM", code = c, description = "", status = DtcStatus.ACTIVE)

    private fun start(run: ResearchRun, targets: List<ResearchTarget>, car: Car, connected: Boolean = true) =
        run.claim(ResearchDepth.QUICK, targets, connected, demo = false, scanning = false, stationary = car.io.stationary())

    @Test fun `a run asks only Mode 22 reads, scans before and after, and names a code that appeared`() = runTest {
        val run = ResearchRun(); val car = Car(answering = setOf(0x7E8))
        car.codes = listOf(listOf(code("P0101")), listOf(code("P0101"), code("U0100")))
        assertNull(start(run, listOf(pcm), car))
        run.run(car.io)
        val s = run.state.value
        assertEquals(End.COMPLETE, s.end); assertEquals(2, car.scans)
        assertEquals(listOf("PCM U0100"), s.newCodes)
        assertEquals(3, car.frames.size)
        assertTrue("every request is a single-frame Mode 22 read: ${car.frames}",
            car.frames.all { Regex("t7E0803 ?22[0-9A-F]{4}0{8}\r".replace(" ?", "")).matches(it) })
        assertEquals(Status.DONE, s.targets.single().status); assertEquals(3, s.targets.single().found)
        assertEquals(5L, s.sessionStartMs)
    }

    @Test fun `a module never heard from gets one identification read and no more when it stays silent`() = runTest {
        val run = ResearchRun(); val car = Car(answering = setOf(0x7E8))
        start(run, listOf(ipc, pcm), car); run.run(car.io)
        val s = run.state.value
        assertEquals(Status.NO_ANSWER, s.targets[0].status); assertEquals(1, s.targets[0].asked); assertEquals(1, s.targets[0].silent)
        assertEquals(1, car.frames.count { it.startsWith("t720") })
        assertEquals(Status.DONE, s.targets[1].status)
        assertEquals(End.COMPLETE, s.end)
    }

    @Test fun `a module never heard from that answers its identification read is asked the rest`() = runTest {
        val run = ResearchRun(); val car = Car(answering = setOf(0x728))
        start(run, listOf(ipc), car); run.run(car.io)
        assertEquals(3, car.frames.size); assertEquals(Status.DONE, run.state.value.targets.single().status)
    }

    @Test fun `it does not start unless the speed is a current zero`() {
        val run = ResearchRun()
        assertEquals(Refusal.MOVING, start(run, listOf(pcm), Car(emptySet(), moving = true)))
        assertEquals(Refusal.SPEED_UNKNOWN, start(run, listOf(pcm), Car(emptySet(), moving = null)))
        assertEquals(Refusal.NO_LINK, start(run, listOf(pcm), Car(emptySet()), connected = false))
        assertEquals(Refusal.DEMO, ResearchRun.refusal(false, true, demo = true, scanning = false, stationary = true))
        assertEquals(Refusal.SCANNING, ResearchRun.refusal(false, true, false, scanning = true, stationary = true))
        assertEquals(ResearchRun.Phase.IDLE, run.state.value.phase)
        assertNull(start(run, listOf(pcm), Car(emptySet())))
        assertEquals(Refusal.RUNNING, start(run, listOf(pcm), Car(emptySet())))
    }

    @Test fun `the car moving ends the run with no further request, the closing scan included`() = runTest {
        val run = ResearchRun(); val car = Car(answering = setOf(0x7E8))
        car.afterRead = { if (it == 1) car.moving = true }
        start(run, listOf(pcm, ipc), car); run.run(car.io)
        val s = run.state.value
        assertEquals(End.MOVED, s.end); assertEquals(1, car.frames.size); assertEquals(1, car.scans); assertNull(s.newCodes)
    }

    @Test fun `the speed turning unknown ends the run with no further request, the closing scan included`() = runTest {
        val run = ResearchRun(); val car = Car(answering = setOf(0x7E8))
        car.afterRead = { if (it == 1) car.moving = null }
        start(run, listOf(pcm, ipc), car); run.run(car.io)
        val s = run.state.value
        assertEquals(End.SPEED_UNKNOWN, s.end); assertEquals(1, car.frames.size); assertEquals(1, car.scans); assertNull(s.newCodes)
    }

    @Test fun `no closing scan when the car moves or the speed turns unknown after the last read`() = runTest {
        for ((after, end) in listOf<Pair<Boolean?, End>>(true to End.MOVED, null to End.SPEED_UNKNOWN)) {
            val run = ResearchRun(); val car = Car(answering = setOf(0x7E8))
            car.afterRead = { if (it == 3) car.moving = after }
            start(run, listOf(pcm), car); run.run(car.io)
            val s = run.state.value
            assertEquals(end, s.end); assertEquals(3, car.frames.size); assertEquals(1, car.scans); assertNull(s.newCodes)
        }
    }

    @Test fun `stop takes effect before the next question and the closing scan still runs`() = runTest {
        val run = ResearchRun(); val car = Car(answering = setOf(0x7E8))
        car.afterRead = { if (it == 2) run.requestStop() }
        start(run, listOf(pcm, ipc), car); run.run(car.io)
        val s = run.state.value
        assertEquals(End.STOPPED, s.end); assertEquals(2, car.frames.size); assertEquals(2, car.scans)
        assertEquals(emptyList<String>(), s.newCodes)
    }

    @Test fun `a failed write ends the run as failed, with what it had`() = runTest {
        val run = ResearchRun(); val car = Car(answering = setOf(0x7E8)); car.failAtRead = 2
        start(run, listOf(pcm), car); run.run(car.io)
        val s = run.state.value
        assertEquals(End.FAILED, s.end); assertEquals(1, s.targets.single().asked); assertEquals(1, car.scans)
        assertTrue(s.detail.orEmpty().isNotEmpty())
        assertNull("a finished run can be started again", start(run, listOf(pcm), Car(emptySet())))
    }

    @Test fun `no plan reaches the restraints address of other Ford platforms (owner decision)`() {
        assertEquals(emptyList<Int>(), ResearchPlan.quick(null).map { it.requestId }.filter { it == 0x737 })
        assertNull(ResearchPlan.deep("RCM"))
    }

    @Test fun `the quick plan asks every address its identification read first, and the deep plan sweeps one module`() {
        val quick = ResearchPlan.quick(null)
        assertTrue(quick.all { it.dids.first() == ResearchPlan.IDENT_DID })
        assertEquals(quick.map { it.requestId }.distinct().size, quick.size)
        assertTrue("an address from another platform is marked", quick.filter { !it.confirmed }.all { it.firstContact && it.exportLabel.endsWith("_unconfirmed") })
        val deep = ResearchPlan.deep("PCM")!!
        assertEquals(0x7E0, deep.requestId); assertEquals(ResearchPlan.IDENT_DID, deep.dids.first())
        assertTrue(deep.dids.containsAll((0x0100..0x0FFF).toList())); assertEquals(deep.dids.size, deep.dids.distinct().size)
        assertNull(ResearchPlan.deep("NOPE"))
    }
}
