package com.openrs.dash

import com.openrs.dash.data.DrivePointEntity
import com.openrs.dash.ui.trip.CHANNELS
import com.openrs.dash.ui.trip.boostChannelOf
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * #846 — TRIP's time-series chart draws each recorded boost point on the line of its own measurement: BOOST for the
 * manifold rule (MANIFOLD, policy boost-v4-manifold), for CAN 0x0F8 and for values recorded before sources were stored;
 * TIP for 0x033E; no line for a point with no reading. Before, a MANIFOLD point matched neither line, so every drive
 * recorded under the manifold rule had no boost line at all.
 */
class TripBoostChannelTest {
    private fun pt(src: String?) = DrivePointEntity(driveId = 1, timestamp = 0, lat = 0.0, lng = 0.0, boostPsi = -9.6, boostSource = src)

    @Test fun `a manifold point is drawn on the BOOST line`() {
        assertEquals("BOOST", boostChannelOf(pt("MANIFOLD")))
    }

    @Test fun `older sources keep their lines, no reading is a gap`() {
        assertEquals("BOOST", boostChannelOf(pt("CAN_0F8")))
        assertEquals("BOOST", boostChannelOf(pt(null)))                  // recorded before sources were stored
        assertEquals("TIP", boostChannelOf(pt("TIP_033E")))
        assertNull(boostChannelOf(pt("NONE")))
    }

    @Test fun `the chart's BOOST channel takes a manifold point and its TIP channel does not`() {
        val boost = CHANNELS.single { it.label == "BOOST" }
        val tip = CHANNELS.single { it.label == "TIP" }
        assertTrue(boost.valid(pt("MANIFOLD")))
        assertFalse(tip.valid(pt("MANIFOLD")))
        assertTrue(tip.valid(pt("TIP_033E")))
        assertFalse(boost.valid(pt("NONE")))
    }
}
