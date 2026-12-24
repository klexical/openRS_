package com.openrs.dash.can

import com.openrs.dash.diagnostics.DiagnosticLogger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.UUID

/**
 * The GATT calls the BLE transport makes (#218) — implemented over `BluetoothGatt` / `BluetoothDevice` by
 * [BleSlcanTransport], and by a fake in unit tests. Every call returns false when the stack refused to start it
 * (no callback will follow).
 */
interface GattLink {
    fun discoverServices(): Boolean
    fun setNotify(service: UUID, characteristic: UUID, enable: Boolean): Boolean
    /** Write the characteristic's CCCD; false = refused, or the characteristic has no CCCD. */
    fun writeCccd(service: UUID, characteristic: UUID, value: ByteArray): Boolean
    fun write(service: UUID, characteristic: UUID, value: ByteArray, writeType: Int): Boolean
    /** Invoke [beforeSubmit] after all characteristic preparation, immediately at stack-call entry.
     * A synchronous notification during the platform call can precede its eventual write ACK. */
    fun writeWithBoundary(service: UUID, characteristic: UUID, value: ByteArray, writeType: Int,
                          beforeSubmit: () -> Unit): Boolean {
        beforeSubmit()
        return write(service, characteristic, value, writeType)
    }
    fun requestMtu(mtu: Int): Boolean
    /**
     * Ask for `BluetoothGatt.CONNECTION_PRIORITY_HIGH` (#513): a shorter connection interval, so more notifications reach
     * the phone each second. A request to the phone's stack, which may renegotiate the link with the adapter or not; no
     * callback follows. Default false (refused), for links that don't offer it.
     */
    fun requestHighConnectionPriority(): Boolean = false
    fun bondState(): Int
    fun createBond(): Boolean
    fun disconnect()
    fun close()
}

/**
 * The BLE transport's setup sequence, write path and line framing, driven by GATT callbacks ([onConnected] …
 * [onNotify]) — Android-free, so the callback sequence is unit-tested (BleTransportTest). Setup stops with a specific
 * error at the step that failed; every wait is bounded:
 *  1. connected → service discovery → a supported layout ([BleAdapterProfile.select]) whose write characteristic is
 *     writable and whose notify characteristic notifies or indicates;
 *  2. the notification subscription (CCCD: notify, or indicate when that is all it supports); an authentication /
 *     encryption failure pairs once ([BleSetupPolicy]) and repeats it;
 *  3. MTU 247 when the stack supports it;
 *  4. the high connection priority (#513), once nothing else is outstanding on the link; refused or not, setup goes on.
 * Writes use the characteristic's own write type (with response when supported, else without) and wait at most
 * [writeTimeoutMs] for the write callback — a missing callback fails the write instead of holding the write lock, and
 * closes the link: the callback names no write, so a late one would otherwise acknowledge the next write.
 * A write's result is one of ([write], #248): sent; possibly delivered (GATT 13 — see [WriteOutcome.POSSIBLY_DELIVERED]);
 * not sent (refused before anything left the phone); or uncertain (failed after it was handed to the stack). Lines are
 * split at MTU − 3 as before; there is no chunking to a smaller size on purpose — the WiCAN Pro's SLCAN parser drops a
 * line whose continuation arrives more than 100 ms after its previous byte (upstream v4.48p `slcan_parse_str`).
 */
class BleGattCore(
    private val adapterType: String?,
    private val setupTimeoutMs: Long = 15_000L,
    private val pairingTimeoutMs: Long = 60_000L,
    private val writeTimeoutMs: Long = 2_000L,
) {
    companion object {
        // android.bluetooth constants (fixed by the platform), so this class stays Android-free
        const val PROPERTY_WRITE_NO_RESPONSE = 0x04
        const val PROPERTY_WRITE = 0x08
        const val PROPERTY_NOTIFY = 0x10
        const val PROPERTY_INDICATE = 0x20
        const val WRITE_TYPE_NO_RESPONSE = 1
        const val WRITE_TYPE_DEFAULT = 2
        val ENABLE_NOTIFICATION = byteArrayOf(0x01, 0x00)
        val ENABLE_INDICATION = byteArrayOf(0x02, 0x00)
        const val BOND_NONE = 10
        const val BOND_BONDING = 11
        const val BOND_BONDED = 12
        const val DEFAULT_MTU = 23
        const val REQUESTED_MTU = 247
    }

    @Volatile var profile: BleAdapterProfile? = null
        private set
    @Volatile var mtu = DEFAULT_MTU
        private set
    /** This attempt's MTU request and its answer, for the export (#253); the core only writes to it. */
    val mtuTrace = BleMtuTrace()
    /** This attempt's notifications and SLCAN lines, for the export's UI timing (#421); the core only writes to it. */
    val delivery = BleDeliveryCounts()
    /** This attempt's connection-priority request (#513): null = not yet asked, false = the stack refused to start it. */
    @Volatile var connectionPriorityRequested: Boolean? = null
        private set
    private var writeType = WRITE_TYPE_DEFAULT
    private var link: GattLink? = null

    private val lines = Channel<ReceivedLine>(256)
    private val lineBuffer = StringBuilder()
    // A terminating fragment must not make already-buffered payload look newly received.
    private var lineStarted = false
    private var lineWall = 0L
    private var lineNanos = 0L
    private var lineElapsed = 0L
    /** The line being received passed [MAX_SLCAN_LINE_CHARS]: it is discarded up to its CR, and the next line starts clean. */
    private var discardingLine = false
    private val writeMutex = Mutex()
    private var cancelledWrite: CompletableDeferred<Int>? = null // guarded by writeMutex
    @Volatile private var writeDone = CompletableDeferred<Int>()       // the write callback's GATT status
    /** A write went unacknowledged: callbacks can no longer be matched to writes, the link is closed for good. */
    @Volatile private var invalidated = false
    /**
     * Why the read side ended (#374), for the connection's LINK_END line: the first of the link-loss callback (with its
     * GATT status) and this core closing the link after an unacknowledged write. Null while open, or closed by the app.
     */
    @Volatile var readEnd: String? = null
        private set
    private val servicesReady = CompletableDeferred<Unit>()
    @Volatile private var subscribeStatus = CompletableDeferred<Int>()
    private val mtuReady = CompletableDeferred<Unit>()

    // ── GATT callbacks (any thread) ──────────────────────────────────────────

    fun onConnected(l: GattLink) {
        link = l
        if (!l.discoverServices()) servicesReady.completeExceptionally(IOException("BLE service discovery couldn't start"))
    }

    internal val lifetime = TransportAttempt()

    fun onDisconnected(status: Int) {
        lifetime.end() // Before waking any writer or reader. Already queued lines can still drain.
        if (readEnd == null) readEnd = "Bluetooth disconnected (GATT $status)"
        val e = IOException("BLE disconnected (GATT $status)")
        if (!writeDone.isCompleted) writeDone.completeExceptionally(e)
        failSetup(IOException("BLE disconnected before setup completed (GATT $status)"))
        lines.close()                                          // EOF — SlcanConnection's retry takes over
    }

    /** [services]: service → characteristic → properties bitmask. */
    fun onServicesDiscovered(status: Int, services: Map<UUID, Map<UUID, Int>>) {
        if (status != BleSetupPolicy.GATT_SUCCESS) {
            servicesReady.completeExceptionally(IOException("BLE service discovery failed (GATT $status)")); return
        }
        val p = BleAdapterProfile.select(services.mapValues { it.value.keys }, adapterType)
        if (p == null) {
            val found = services.keys.joinToString { it.toString().substring(4, 8).uppercase() }
            servicesReady.completeExceptionally(IOException("No supported adapter service (found: ${found.ifEmpty { "none" }}) — " +
                "check the adapter's BLE is enabled and set to SLCAN")); return
        }
        val chars = services.getValue(p.service)
        val wp = chars.getValue(p.write)
        writeType = when {
            wp and PROPERTY_WRITE != 0 -> WRITE_TYPE_DEFAULT
            wp and PROPERTY_WRITE_NO_RESPONSE != 0 -> WRITE_TYPE_NO_RESPONSE
            else -> { servicesReady.completeExceptionally(IOException("${p.name}: write characteristic isn't writable")); return }
        }
        if (chars.getValue(p.notify) and (PROPERTY_NOTIFY or PROPERTY_INDICATE) == 0) {
            servicesReady.completeExceptionally(IOException("${p.name}: notify characteristic can't notify")); return
        }
        notifyProps = chars.getValue(p.notify)
        profile = p
        servicesReady.complete(Unit)
    }
    private var notifyProps = 0

    fun onDescriptorWrite(isCccd: Boolean, status: Int) { if (isCccd && !subscribeStatus.isCompleted) subscribeStatus.complete(status) }

    fun onMtuChanged(newMtu: Int, status: Int) {
        mtu = if (status == BleSetupPolicy.GATT_SUCCESS) newMtu else DEFAULT_MTU
        mtuTrace.callback(newMtu, status, mtu)
        if (!mtuReady.isCompleted) mtuReady.complete(Unit)
    }

    fun onWrite(status: Int) {
        if (invalidated) return                                // a late callback for a write that already timed out
        writeDone.complete(status)
    }

    /**
     * Notification bytes on [characteristic]; a frame may span notifications, a notification may hold several. A line past
     * [MAX_SLCAN_LINE_CHARS] is refused whole and counted; with the line queue full the newest line is dropped and counted.
     * Each notification and the non-empty lines it completes go to [delivery] for the export's UI timing (#421).
     */
    fun onNotify(characteristic: UUID, bytes: ByteArray) {
        if (characteristic != profile?.notify) return
        val nanos = System.nanoTime()
        val elapsedNanos = android.os.SystemClock.elapsedRealtimeNanos()
        val wall = DiagnosticLogger.sessionClock()
        var completed = 0                                      // SLCAN lines this notification ended (#421)
        for (b in bytes) {
            if (b.toInt() and 0xFF == 0x0D) {
                val line = lineBuffer.toString(); lineBuffer.clear()
                val started = lineStarted
                lineStarted = false
                if (discardingLine) { discardingLine = false; continue }
                if (line.isNotEmpty()) {
                    completed++
                    val sent = lines.trySend(ReceivedLine(line,
                        if (started) lineWall else wall,
                        if (started) lineNanos else nanos,
                        if (started) lineElapsed else elapsedNanos))
                    if (sent.isFailure && !sent.isClosed) DiagnosticLogger.countLineDropped()   // full; closed = link gone
                }
            } else if (discardingLine) {
                continue
            } else if (lineBuffer.length < MAX_SLCAN_LINE_CHARS) {
                // The protocol permits a single leading LF carried over from the previous CRLF.
                // It is not evidence for ownership of the next substantive line.
                if (!lineStarted && !(lineBuffer.isEmpty() && b == 0x0A.toByte())) {
                    lineWall = wall
                    lineNanos = nanos
                    lineElapsed = elapsedNanos
                    lineStarted = true
                }
                lineBuffer.append(b.toInt().toChar())
            } else {
                discardingLine = true
                lineStarted = false
                lineBuffer.clear()
                DiagnosticLogger.countOverlongLine()
            }
        }
        delivery.notified(completed)
    }

    // ── Transport ────────────────────────────────────────────────────────────

    /** Waits for the connection callbacks and runs the setup steps; throws IOException naming the failed step. */
    suspend fun setup() {
        withTimeoutOrNull(setupTimeoutMs) { servicesReady.await() } ?: throw IOException("BLE connection timed out")
        val l = link ?: throw IOException("BLE not connected")
        val p = profile ?: throw IOException("BLE layout not selected")
        var retried = false
        while (true) {
            subscribeStatus = CompletableDeferred()
            if (!l.setNotify(p.service, p.notify, true)) throw IOException("BLE notification setup refused by the phone")
            val value = if (notifyProps and PROPERTY_NOTIFY != 0) ENABLE_NOTIFICATION else ENABLE_INDICATION
            if (!l.writeCccd(p.service, p.notify, value)) throw IOException("BLE subscription write couldn't be sent")
            val status = withTimeoutOrNull(setupTimeoutMs) { subscribeStatus.await() }
                ?: throw IOException("BLE notification subscription timed out")
            when (val action = BleSetupPolicy.afterSubscribe(status, retried)) {
                BleSetupPolicy.Action.Proceed -> break
                BleSetupPolicy.Action.BondAndRetry -> { bond(l); retried = true }
                is BleSetupPolicy.Action.Fail -> throw IOException(action.message)
            }
        }
        val started = l.requestMtu(REQUESTED_MTU)
        mtuTrace.requested(REQUESTED_MTU, started)
        if (started) withTimeoutOrNull(5_000L) { mtuReady.await() } ?: mtuTrace.waitTimedOut()
        // #513: a Bluetooth session ran at about a seventh of the Wi-Fi rate, in groups of at most 9 lines about every
        // 28 ms, as if the link carried one notification per connection event at a long interval; the app had never
        // asked for a shorter one. Asked after the MTU exchange, so no other request is outstanding on the link.
        connectionPriorityRequested = l.requestHighConnectionPriority()
    }

    private suspend fun bond(l: GattLink) {
        if (l.bondState() == BOND_BONDED) return
        if (!l.createBond() && l.bondState() != BOND_BONDING) throw IOException("Couldn't start pairing with the adapter")
        var seenBonding = l.bondState() == BOND_BONDING
        val outcome = withTimeoutOrNull(pairingTimeoutMs) {
            while (true) {
                when (l.bondState()) {
                    BOND_BONDED -> return@withTimeoutOrNull true
                    BOND_BONDING -> seenBonding = true
                    BOND_NONE -> if (seenBonding) return@withTimeoutOrNull false
                }
                delay(250L)
            }
            @Suppress("UNREACHABLE_CODE") false
        }
        when (outcome) {
            true -> Unit
            false -> throw IOException("Pairing was refused or failed")
            null -> throw IOException("Pairing timed out — accept the pairing request on the phone")
        }
    }

    suspend fun readReceivedLine(): ReceivedLine? = try { lines.receive() } catch (_: Exception) { null }
    suspend fun readLine(): String? = readReceivedLine()?.text

    suspend fun writeLine(frame: String) { write(frame) }

    private fun retire(reason: String) {
        invalidated = true
        if (readEnd == null) readEnd = reason
        close()
    }

    /** Writes [frame] (split at MTU − 3) and says what that established; throws [WriteFailure] not-sent / uncertain. */
    suspend fun write(frame: String, beforeSubmit: () -> Unit = {}): WriteOutcome = writeMutex.withLock {
        if (invalidated) throw WriteFailure.notSent("BLE link closed after an unacknowledged write")
        // GATT callbacks carry no request ID. A cancelled caller can leave one callback outstanding.
        // Keep its original slot until it arrives, or retire the link without sending the queued line.
        cancelledWrite?.let { prior ->
            val drained = try {
                withTimeoutOrNull(writeTimeoutMs) { prior.await() } != null
            } catch (_: IOException) { false }
            cancelledWrite = null
            if (!drained) {
                invalidated = true
                if (readEnd == null) readEnd = "Bluetooth link closed after an unacknowledged write"
                close()
                throw WriteFailure.notSent("BLE link closed after an unacknowledged write")
            }
        }
        if (readEnd != null) throw WriteFailure.notSent("BLE disconnected")
        val l = link ?: throw WriteFailure.notSent("BLE not connected")
        val p = profile ?: throw WriteFailure.notSent("BLE not set up")
        val payload = frame.toByteArray(Charsets.ISO_8859_1)
        val max = mtu - 3                                       // ATT overhead
        val writer = kotlin.coroutines.coroutineContext
        var outcome = WriteOutcome.SENT
        var offset = 0
        while (offset < payload.size) {
            val end = minOf(offset + max, payload.size)
            writeDone = CompletableDeferred()
            val bytes = payload.copyOfRange(offset, end)
            // Polls share this lock. A queued command is still unsent until the stack takes the first part.
            // SLCAN cannot be acted on until the terminating CR. At MTU 23 that is in part two.
            fun submitPart(): Boolean {
                return l.writeWithBoundary(p.service, p.write, bytes, writeType) {
                    writer.ensureActive() // cancellation while preparing this characteristic
                    if (end == payload.size) beforeSubmit()
                }
            }
            val accepted = try {
                writer.ensureActive()
                if (offset == 0) CommandPermit.submit { submitPart() } else submitPart()
            } catch (e: Exception) {
                if (offset > 0) {
                    retire("Bluetooth link closed with an incomplete line")
                    if (e !is kotlinx.coroutines.CancellationException) {
                        throw WriteFailure.uncertain("BLE write interrupted after $offset of ${payload.size} bytes", e)
                    }
                }
                throw e
            }
            if (!accepted) {
                // A prior fragment may still be in the adapter parser. Never append another line to that prefix.
                if (offset > 0) retire("Bluetooth link closed with an incomplete line")
                throw if (offset == 0) WriteFailure.notSent("BLE write couldn't be sent (stack busy or not connected)")
                    else WriteFailure.uncertain("BLE write couldn't be sent after $offset of ${payload.size} bytes")
            }
            val status = try {
                withTimeoutOrNull(writeTimeoutMs) { writeDone.await() } ?: run {
                    // Android's write callback carries no request id, so this write's late callback could not be told
                    // from the next write's — close the link instead of reusing it (#218). The reader sees EOF and
                    // SlcanConnection reconnects with a new transport; later writes here fail at once.
                    invalidated = true
                    if (readEnd == null) readEnd = "Bluetooth link closed after an unacknowledged write"
                    close()
                    throw WriteFailure.uncertain("BLE write not acknowledged in $writeTimeoutMs ms — link closed")
                }
            } catch (e: IOException) {
                if (end < payload.size || offset > 0) retire("Bluetooth link closed with an incomplete line")
                if (WriteFailure.isUncertain(e)) throw e
                throw WriteFailure.uncertain("BLE write interrupted (${e.message})", e)   // disconnected / closed mid-write
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) {
                    // Submission succeeded but its callback has no request id. Retire this link before
                    // the mutex releases so neither its callback nor its +FRS reply can answer a later write.
                    if (end < payload.size || offset > 0) {
                        retire("Bluetooth link closed with an incomplete line")
                    } else if (frame.startsWith("AT+FRS=")) {
                        retire("Bluetooth link closed during an outstanding command")
                    } else {
                        cancelledWrite = writeDone
                    }
                    throw e
                }
                if (end < payload.size || offset > 0) retire("Bluetooth link closed with an incomplete line")
                throw WriteFailure.uncertain("BLE write failed: ${e.message}", e)
            }
            when (status) {
                BleSetupPolicy.GATT_SUCCESS -> Unit
                BleSetupPolicy.GATT_INVALID_ATTRIBUTE_LENGTH -> outcome = WriteOutcome.POSSIBLY_DELIVERED
                else -> {
                    if (end < payload.size || offset > 0) retire("Bluetooth link closed with an incomplete line")
                    throw WriteFailure.uncertain(BleSetupPolicy.afterWrite(status) ?: "BLE write failed (GATT $status)")
                }
            }
            offset = end
        }
        outcome
    }

    fun close() {
        lifetime.end()
        if (!writeDone.isCompleted) writeDone.completeExceptionally(IOException("BLE closed"))
        failSetup(IOException("BLE closed"))
        link?.let { try { it.disconnect(); it.close() } catch (_: Exception) { } }
        link = null
        lines.close()
    }

    private fun failSetup(e: Exception) {
        if (!servicesReady.isCompleted) servicesReady.completeExceptionally(e)
        if (!subscribeStatus.isCompleted) subscribeStatus.completeExceptionally(e)
        if (!mtuReady.isCompleted) mtuReady.completeExceptionally(e)
    }
}
