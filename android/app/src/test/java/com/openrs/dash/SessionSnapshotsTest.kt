package com.openrs.dash

import com.openrs.dash.service.SessionSnapshots
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Test

/** A session's snapshot loop never outlives its stop, in any order of start and stop (#719). */
@OptIn(ExperimentalCoroutinesApi::class)
class SessionSnapshotsTest {
    private val scope = TestScope()
    private val dispatcher = StandardTestDispatcher(scope.testScheduler)
    private var nextId = 1L
    private val written = ArrayList<Long>()
    private val closed = ArrayList<Long>()
    private val sessions = SessionSnapshots(scope, dispatcher, periodMs = 5_000L,
        open = { nextId++ }, snapshot = { written += it }, close = { closed += it })

    @Test fun `a stop before the session's row is written leaves no loop running`() {
        sessions.start()
        sessions.stop()                       // the job has not run yet: the old code cancelled nothing here
        scope.runCurrent()
        scope.advanceTimeBy(60_000L)
        assertEquals(emptyList<Long>(), written)
        assertEquals(-1L, sessions.sessionId)
    }

    @Test fun `a second start ends the first session's loop`() {
        sessions.start(); scope.runCurrent()
        sessions.start(); scope.runCurrent()
        scope.advanceTimeBy(5_001L)
        assertEquals(listOf(2L), written)     // one loop, the new session's
        assertEquals(listOf(1L), closed)
        assertEquals(2L, sessions.sessionId)
    }

    @Test fun `stop ends the loop and closes the session once`() {
        sessions.start(); scope.runCurrent()
        scope.advanceTimeBy(10_001L)
        sessions.stop(); scope.runCurrent()
        scope.advanceTimeBy(30_000L)
        assertEquals(listOf(1L, 1L), written)
        assertEquals(listOf(1L), closed)
    }
}
