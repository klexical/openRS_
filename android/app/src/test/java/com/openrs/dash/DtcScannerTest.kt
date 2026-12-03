package com.openrs.dash

import com.openrs.dash.data.DtcStatus
import com.openrs.dash.diagnostics.DtcScanner
import org.junit.Assert.*
import org.junit.Test

class DtcScannerTest {

    // ═════════════════════════════════════════════════════════════════════════
    // decodeDtcCode — SAE J2012 two-byte → alphanumeric string
    //
    // Byte layout:
    //   high[7:6] = system prefix (00=P, 01=C, 10=B, 11=U)
    //   high[5:4] = first digit (0-3)
    //   high[3:0] = second hex digit
    //   mid[7:4]  = third hex digit
    //   mid[3:0]  = fourth hex digit
    // ═════════════════════════════════════════════════════════════════════════

    @Test fun `decodeDtcCode system prefix P`() {
        // high=0x00 → bits 7-6 = 00 → P, rest zeros
        assertEquals("P0000", DtcScanner.decodeDtcCode(0x00, 0x00))
    }

    @Test fun `decodeDtcCode system prefix C`() {
        // high=0x40 → bits 7-6 = 01 → C
        assertEquals("C0000", DtcScanner.decodeDtcCode(0x40, 0x00))
    }

    @Test fun `decodeDtcCode system prefix B`() {
        // high=0x80 → bits 7-6 = 10 → B
        assertEquals("B0000", DtcScanner.decodeDtcCode(0x80, 0x00))
    }

    @Test fun `decodeDtcCode system prefix U`() {
        // high=0xC0 → bits 7-6 = 11 → U
        assertEquals("U0000", DtcScanner.decodeDtcCode(0xC0, 0x00))
    }

    @Test fun `decodeDtcCode common powertrain code P0123`() {
        // P0123: high = 0b_00_01_0010 = 0x12, mid = 0x30 (d3=3, d4=0) → wait
        // P = 00, d1=0, d2=1, d3=2, d4=3
        // high = 00_00_0001 = 0x01, mid = 0x23
        assertEquals("P0123", DtcScanner.decodeDtcCode(0x01, 0x23))
    }

    @Test fun `decodeDtcCode Ford-specific P2BAF`() {
        // P2BAF: P=00, d1=2, d2=B(11), d3=A(10), d4=F(15)
        // high = 00_10_1011 = 0x2B, mid = 0xAF
        assertEquals("P2BAF", DtcScanner.decodeDtcCode(0x2B, 0xAF))
    }

    @Test fun `decodeDtcCode all hex digits max P3FFF`() {
        // P3FFF: P=00, d1=3, d2=F, d3=F, d4=F
        // high = 00_11_1111 = 0x3F, mid = 0xFF
        assertEquals("P3FFF", DtcScanner.decodeDtcCode(0x3F, 0xFF))
    }

    @Test fun `decodeDtcCode U-code network fault U0100`() {
        // U0100: U=11, d1=0, d2=1, d3=0, d4=0
        // high = 11_00_0001 = 0xC1, mid = 0x00
        assertEquals("U0100", DtcScanner.decodeDtcCode(0xC1, 0x00))
    }

    @Test fun `decodeDtcCode B-code body fault B1342`() {
        // B1342: B=10, d1=1, d2=3, d3=4, d4=2
        // high = 10_01_0011 = 0x93, mid = 0x42
        assertEquals("B1342", DtcScanner.decodeDtcCode(0x93, 0x42))
    }

    @Test fun `decodeDtcCode C-code chassis fault C0034`() {
        // C0034: C=01, d1=0, d2=0, d3=3, d4=4
        // high = 01_00_0000 = 0x40, mid = 0x34
        assertEquals("C0034", DtcScanner.decodeDtcCode(0x40, 0x34))
    }

    @Test fun `decodeDtcCode all bits set UFFFF`() {
        // high=0xFF → U (11), d1=3, d2=F; mid=0xFF → d3=F, d4=F
        assertEquals("U3FFF", DtcScanner.decodeDtcCode(0xFF, 0xFF))
    }

    // ═════════════════════════════════════════════════════════════════════════
    // classifyStatus — the status byte's flags (ISO 14229-1 names) grouped as scan tools show them (#745, owner's pick:
    // Active / Pending / History)
    //
    // bit 0 testFailed, bit 1 testFailedThisOperationCycle → ACTIVE: failed on the latest test, or earlier in this cycle
    // bit 3 confirmedDTC                                    → PERMANENT, shown as "History": held, not reported as failing
    // bit 2 pendingDTC (not confirmed)                      → PENDING
    // bit 5 testFailedSinceLastClear alone                  → PERMANENT ("History")
    // bit 7 warningIndicatorRequested                       → the "Warning lamp on" tag, beside any status
    // ═════════════════════════════════════════════════════════════════════════

    private fun statusOf(vararg bytes: Int) = bytes.map { DtcScanner.classifyStatus(it) }.distinct()

    @Test fun `a code that failed on the latest test or earlier in this cycle is Active (#745)`() {
        // Bit 1 counts: a module need not support bit 0, and then a present fault would never read Active
        assertEquals(listOf(DtcStatus.ACTIVE), statusOf(0x01, 0x02, 0x03, 0x09, 0x05, 0x0A, 0x0E, 0x2F, 0xAF, 0xFF))
    }

    @Test fun `a code held from an earlier failure and not reported as failing is History (#745)`() {
        // confirmed; confirmed + failed since the last clear; + test not completed this cycle; + pending; + the lamp
        assertEquals(listOf(DtcStatus.PERMANENT), statusOf(0x08, 0x28, 0x48, 0x0C, 0x2C, 0x88))
        assertEquals("failed since the last clear, neither pending nor confirmed", DtcStatus.PERMANENT, DtcScanner.classifyStatus(0x20))
    }

    @Test fun `a code detected but not confirmed, and not reported as failing, is Pending (#745)`() {
        assertEquals(listOf(DtcStatus.PENDING), statusOf(0x04, 0x24, 0x44, 0x84))
    }

    @Test fun `no failed, pending or stored flag is Unknown`() {
        assertEquals(listOf(DtcStatus.UNKNOWN), statusOf(0x00, 0x80, 0x10, 0x40))
    }

    @Test fun `the warning lamp flag is the tag beside the status, for the scan just made (#745)`() {
        fun one(status: Int) = DtcScanner.parsePayload("PCM", byteArrayOf(0x59, 0x02, 0xFF.toByte(), 0x01, 0x23, 0x00, status.toByte())).single()
        val lamp = one(0x88)
        assertEquals(true, lamp.warningLamp)
        assertEquals("History · Warning lamp on", com.openrs.dash.ui.dtcStatusLine(lamp))
        assertTrue(com.openrs.dash.ui.dtcExplanation(lamp).endsWith("The module asks for a warning lamp for this code."))
        val none = one(0x08)
        assertEquals(false, none.warningLamp)
        assertEquals("History", com.openrs.dash.ui.dtcStatusLine(none))
        assertEquals(DtcStatus.PERMANENT.explanation, com.openrs.dash.ui.dtcExplanation(none))
        assertEquals("Active · Warning lamp on", com.openrs.dash.ui.dtcStatusLine(one(0x8B)))
    }

    // ═════════════════════════════════════════════════════════════════════════
    // parsePayload — UDS 0x19/02 response → DtcResult list
    //
    // Layout: [0x59, 0x02, availMask, DTC_high, DTC_mid, statusByte, ...]
    // ═════════════════════════════════════════════════════════════════════════

    @Test fun `parsePayload empty array returns empty`() {
        assertTrue(DtcScanner.parsePayload("PCM", byteArrayOf()).isEmpty())
    }

    @Test fun `parsePayload too short returns empty`() {
        assertTrue(DtcScanner.parsePayload("PCM", byteArrayOf(0x59, 0x02)).isEmpty())
    }

    @Test fun `parsePayload wrong service ID returns empty`() {
        // 0x7F = negative response, not 0x59
        assertTrue(DtcScanner.parsePayload("PCM", byteArrayOf(0x7F, 0x19, 0x12)).isEmpty())
    }

    @Test fun `parsePayload header only no DTCs`() {
        // Valid header (59 02 FF) but no DTC records
        val payload = byteArrayOf(0x59, 0x02, 0xFF.toByte())
        assertTrue(DtcScanner.parsePayload("PCM", payload).isEmpty())
    }

    // ISO 14229-1 reportDTCByStatusMask records are 4 bytes: DTC high, middle, low (failure type), status.
    // (These fixtures used 3-byte records before #215 — the layout python-udsoncan and ISO 14229 don't use.)

    @Test fun `parsePayload single DTC parsed correctly`() {
        // 59 02 FF [01 23 1C 09] → P0123, failure type 1C, status 09 (testFailed) → ACTIVE
        val payload = byteArrayOf(0x59, 0x02, 0xFF.toByte(), 0x01, 0x23, 0x1C, 0x09)
        val results = DtcScanner.parsePayload("PCM", payload)
        assertEquals(1, results.size)
        assertEquals("PCM", results[0].module)
        assertEquals("P0123", results[0].code)
        assertEquals(0x1C, results[0].failureType)
        assertEquals(DtcStatus.ACTIVE, results[0].status)
    }

    @Test fun `parsePayload multiple DTCs parsed`() {
        // Two DTCs: P0123 ACTIVE + U0100 confirmed only (History, stored as PERMANENT)
        val payload = byteArrayOf(
            0x59, 0x02, 0xFF.toByte(),
            0x01, 0x23, 0x00, 0x01,          // P0123-00, status=ACTIVE
            0xC1.toByte(), 0x00, 0x00, 0x08  // U0100-00, confirmed only
        )
        val results = DtcScanner.parsePayload("BCM", payload)
        assertEquals(2, results.size)
        assertEquals("P0123", results[0].code)
        assertEquals(DtcStatus.ACTIVE, results[0].status)
        assertEquals("U0100", results[1].code)
        assertEquals(DtcStatus.PERMANENT, results[1].status)
        assertTrue(results.all { it.module == "BCM" })
    }

    @Test fun `parsePayload zero-padded DTCs skipped`() {
        // An all-zero DTC is padding
        val payload = byteArrayOf(
            0x59, 0x02, 0xFF.toByte(),
            0x00, 0x00, 0x00, 0x01,          // zero padding — skip
            0x01, 0x23, 0x00, 0x04           // P0123, PENDING
        )
        val results = DtcScanner.parsePayload("ABS", payload)
        assertEquals(1, results.size)
        assertEquals("P0123", results[0].code)
    }

    @Test fun `parsePayload lists a record only when one of its fault bits is set (#745)`() {
        // ISO 14229-1 DTC status byte: bit 4 = test not completed since the last clear, bit 6 = test not completed this
        // operation cycle. Neither says the test failed; a module that reports them returns every code it supports
        // that way after a clear.
        fun statusesListed(vararg status: Int) = status.filter { st ->
            DtcScanner.parsePayload("PCM", byteArrayOf(0x59, 0x02, 0xFF.toByte(), 0x01, 0x23, 0x00, st.toByte())).isNotEmpty()
        }
        assertEquals("no fault bit: not listed", emptyList<Int>(), statusesListed(0x00, 0x10, 0x40, 0x50))
        // failed, failed this cycle, pending, confirmed, failed since the last clear, warning lamp requested, and mixes
        val faults = intArrayOf(0x01, 0x02, 0x04, 0x08, 0x20, 0x80, 0x09, 0x58, 0x2F, 0xFF)
        assertEquals(faults.toList(), statusesListed(*faults))
    }

    @Test fun `recordsWithoutFault names the records parsePayload leaves out (#745)`() {
        val payload = byteArrayOf(
            0x59, 0x02, 0xFF.toByte(),
            0x01, 0x23, 0x00, 0x09,          // P0123, failed + confirmed
            0xC1.toByte(), 0x00, 0x00, 0x50, // U0100, tests not completed only
            0x00, 0x00, 0x00, 0x00,          // padding: not a record
            0x01, 0x71, 0x00, 0x10,          // P0171, test not completed since the last clear only
        )
        assertEquals(listOf("P0123"), DtcScanner.parsePayload("PCM", payload).map { it.code })
        assertEquals(listOf("U0100-00 status 0x50", "P0171-00 status 0x10"), DtcScanner.recordsWithoutFault(payload))
    }

    @Test fun `the status names are Active, Pending and History, under the stored names (#745)`() {
        assertEquals(listOf("Active", "Pending", "History", "Unknown"), DtcStatus.entries.map { it.label })
        // Saved scans (Room `dtc_codes.status`) and the export's `status` hold the constant's name: it does not change
        assertEquals(listOf("ACTIVE", "PENDING", "PERMANENT", "UNKNOWN"), DtcStatus.entries.map { it.name })
        // The sentences say what the flags say. Bit 1 alone is "failed earlier in this cycle", not "failing now"; with
        // bit 6 set the check has not run this cycle, so History never says the fault was not there
        val history = DtcStatus.PERMANENT.explanation
        assertTrue(history, "did not report it as failing" in history && "its check may not have run yet" in history)
        assertTrue(history, "clear removes it" in history && "Will not clear" !in history && "was not failing" !in history)
        assertTrue(DtcStatus.PENDING.explanation, "not yet confirmed" in DtcStatus.PENDING.explanation)
        val active = DtcStatus.ACTIVE.explanation
        assertTrue(active, "failed on its latest test, or earlier in this ignition cycle" in active && "failing now" !in active)
        // Bit 7 alone reads Unknown beside the lamp tag: the sentence must not say no flag is set
        assertTrue(DtcStatus.UNKNOWN.explanation, "no failed, pending or confirmed flag" in DtcStatus.UNKNOWN.explanation)
    }

    @Test fun `DIAG's scan line and clear dialog name the three statuses, never permanent or confirmed (#745)`() {
        // A permanent code is one a clear cannot remove; the scan does not read that class and the clear cannot remove it
        val texts = listOf(com.openrs.dash.ui.DTC_SCAN_HINT, com.openrs.dash.ui.dtcClearBody(6, "PCM, BCM"))
        texts.forEach { text ->
            assertTrue(text, "active, pending, and history" in text)
            assertTrue(text, !text.contains("permanent", ignoreCase = true) && !text.contains("confirmed", ignoreCase = true))
        }
    }

    @Test fun `GARAGE's clear button, its running line and its dialog use plain words, no service number (#808)`() {
        val texts = listOf(com.openrs.dash.ui.DTC_CLEAR_BUTTON, com.openrs.dash.ui.DTC_CLEARING_LINE,
            com.openrs.dash.ui.dtcClearBody(6, "PCM, BCM, ABS, AWD, PSCM, GFM"))
        texts.forEach { text ->
            listOf("0x14", "UDS", "DTC", "ECU", "Service").forEach { term -> assertTrue("$term in: $text", term !in text) }
            assertTrue(text, "fault codes" in text.lowercase())
        }
        assertTrue(com.openrs.dash.ui.dtcClearBody(6, "PCM, BCM").startsWith("This asks all 6 modules (PCM, BCM)"))
    }

    @Test fun `parsePayload trailing incomplete record ignored and the reply classified malformed`() {
        val payload = byteArrayOf(
            0x59, 0x02, 0xFF.toByte(),
            0x01, 0x23, 0x00, 0x01,          // P0123, ACTIVE
            0xAB.toByte(), 0xCD.toByte()     // incomplete — only 2 bytes
        )
        assertEquals(1, DtcScanner.parsePayload("PCM", payload).size)
        assertEquals(com.openrs.dash.data.DtcReply.Malformed, com.openrs.dash.data.DtcReply.classify(payload))
    }
}
