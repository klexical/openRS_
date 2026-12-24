package com.openrs.dash.diagnostics

import com.openrs.dash.data.FreezeFrame

/** UDS ReadDTCInformation. Neither a live Mode 22 response nor a generic PID establishes a snapshot layout. */
object FreezeFrameParser {
    /** 59 03, then whole tuples of three DTC bytes and a snapshot number. FF requests all records. */
    fun parseSnapshotIdentification(payload: ByteArray): List<Pair<ByteArray, Int>> {
        if (!hasHeader(payload, 0x03) || (payload.size - 2) % 4 != 0) return emptyList()
        return buildList {
            for (offset in 2 until payload.size step 4) {
                val record = payload[offset + 3].toInt() and 0xFF
                if (record == 0xFF || (payload[offset].toInt() == 0 && payload[offset + 1].toInt() == 0)) continue
                add(payload.copyOfRange(offset, offset + 3) to record)
            }
        }.distinctBy { (dtc, record) -> dtc.toList() to record }
    }

    /** Check the complete echo while the transport can still wait for the requested record. */
    internal fun matchesRecord(dtc: ByteArray, record: Int, reply: ByteArray): Boolean =
        dtc.size == 3 && record in 0..0xFE && hasHeader(reply, 0x04) &&
            reply.size >= FreezeFrame.DATA_OFFSET && dtc.indices.all { reply[2 + it] == dtc[it] } &&
            (reply[6].toInt() and 0xFF) == record

    /** 59 04, requested DTC (including failure type), status, requested record, identifier count, data. */
    fun parseRecord(dtc: ByteArray, record: Int, reply: ByteArray): FreezeFrame? {
        if (!matchesRecord(dtc, record, reply)) return null
        val count = reply[7].toInt() and 0xFF
        // Conservative acceptance rule for the two-byte DID convention. Even with at least one data byte
        // each, the individual widths and units remain unknown. Never search the data for another DID.
        if (count == 0 || reply.size - FreezeFrame.DATA_OFFSET < count * 3) return null
        return FreezeFrame(record, count, reply)
    }

    internal fun hasHeader(payload: ByteArray, subFunction: Int) =
        payload.size >= 2 && payload[0].toInt() == 0x59 && payload[1].toInt() == subFunction
}
