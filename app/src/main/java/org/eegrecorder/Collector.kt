package org.eegrecorder

import io.grpc.CallOptions
import io.grpc.Channel
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.stub.ClientCalls
import java.io.ByteArrayOutputStream
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Asks the vendor app for data (GetFrame) in a loop, inside the phone, while the amplifier is in
 * EEG or impedance mode. Each answer goes to the recorder (saving) and into a queue for the desktop.
 *
 * The desktop's own GetFrame requests are answered from that queue. So a Wi-Fi gap only delays
 * the desktop; the phone keeps collecting. One thread does all polling, so requests to the
 * vendor app never overlap (it handles them one at a time anyway).
 */
class Collector(
    private val vendor: Channel,
    private val onResponse: (ByteArray) -> Unit,
    private val desktopAwayMs: Long = 10_000,
    private val maxQueueBytes: Long = 256L shl 20,
    private val pollDeadlineMs: Long = 2_000,
) {
    sealed class Item {
        class Data(val bytes: ByteArray) : Item()
        class Error(val status: Status) : Item()
    }

    private val lock = Object()
    @Volatile var active = false
        private set

    /**
     * True from the moment the desktop asks for EEG/impedance mode (before the vendor app has even
     * switched) until streaming stops. While true, the desktop's GetFrame is always answered from the
     * phone's queue and never forwarded, so the desktop and the phone never both take data from the
     * vendor app (each sample can only be taken once).
     */
    @Volatile var servingDesktop = false
        private set
    @Volatile private var handle = 0L
    @Volatile private var closed = false

    private val queue = LinkedBlockingDeque<Item>()
    private val queuedBytes = AtomicLong()
    @Volatile private var lastDesktopTake = Session.monotonicMs()
    @Volatile private var desktopAway = false
    private var droppedForDesktop = 0L

    val responses = AtomicLong()
    val bytes = AtomicLong()
    val errors = AtomicLong()

    private val thread = Thread({ loop() }, "eegrec-collector").apply { isDaemon = true; start() }

    /** The desktop asked for a streaming mode: from now on its GetFrame is served from the queue. */
    fun expectStreaming() {
        servingDesktop = true
    }

    /** The streaming mode change failed at the vendor app. */
    fun streamingFailed() {
        synchronized(lock) { if (!active) servingDesktop = false }
    }

    fun start(handle: Long) {
        synchronized(lock) {
            servingDesktop = true
            this.handle = handle
            if (!active) {
                active = true
                lastDesktopTake = Session.monotonicMs()
                EventLog.log("collector: started, polling the vendor app (handle $handle)")
            }
            lock.notifyAll()
        }
    }

    fun stop(reason: String) {
        synchronized(lock) {
            if (active) EventLog.log("collector: stopped ($reason)")
            active = false
            servingDesktop = false
        }
    }

    fun close() {
        closed = true
        stop("closing")
        synchronized(lock) { lock.notifyAll() }
    }

    fun hasQueued() = queue.isNotEmpty()

    /** From now on nothing is kept for the desktop (end impedance check on Stop). */
    fun phoneOnly() {
        phoneOnly = true
        queue.clear(); queuedBytes.set(0)
    }
    @Volatile private var phoneOnly = false

    fun secondsSinceDesktop() = (Session.monotonicMs() - lastDesktopTake) / 1000

    fun queuedKb() = queuedBytes.get() / 1024

    /**
     * For the desktop's GetFrame: waits up to [waitMs] for data, then returns everything queued
     * (several vendor answers joined into one: concatenated protobuf messages simply merge their
     * repeated frame lists). An error from the vendor app is returned on its own, in order.
     */
    fun takeForDesktop(waitMs: Long): Item? {
        lastDesktopTake = Session.monotonicMs()
        if (desktopAway) {
            desktopAway = false
            EventLog.log("desktop is asking for data again")
        }
        val first = queue.poll(waitMs, TimeUnit.MILLISECONDS) ?: return null
        account(first, -1)
        if (first is Item.Error) return first
        val out = ByteArrayOutputStream()
        out.write((first as Item.Data).bytes)
        while (out.size() < MAX_ANSWER_BYTES) { // small answers: a catch-up never sends one huge message
            val next = queue.peekFirst()
            if (next !is Item.Data) break
            if (queue.pollFirst() !== next) break
            account(next, -1)
            out.write(next.bytes)
        }
        return Item.Data(out.toByteArray())
    }

    private fun loop() {
        val method = Edi.method("Amplifier_GetFrame")
        var lastStats = Session.monotonicMs()
        var lastResponses = 0L; var lastBytes = 0L
        while (!closed) {
            synchronized(lock) { while (!active && !closed) lock.wait(1000) }
            if (closed) break
            try {
                val req = Pb.varintField(1, handle) // Amplifier_GetFrameRequest { AmplifierHandle = 1 }
                val resp = ClientCalls.blockingUnaryCall(
                    vendor, method, CallOptions.DEFAULT.withDeadlineAfter(pollDeadlineMs, TimeUnit.MILLISECONDS), req,
                )
                responses.incrementAndGet()
                bytes.addAndGet(resp.size.toLong())
                try {
                    onResponse(resp)
                } catch (e: Exception) {
                    EventLog.log("ERROR in recorder (relaying continues): $e")
                }
                enqueue(Item.Data(resp))
                // Normally the vendor app waits until data is ready. If it ever answers at once with no data
                // (e.g. during a mode change), don't ask again straight away: that would spin and hold its queue.
                if (Edi.frameList(resp).isEmpty()) Thread.sleep(EMPTY_ANSWER_PAUSE_MS)
            } catch (e: StatusRuntimeException) {
                if (closed) break // the recorder itself is stopping (Stop pressed): not an error
                errors.incrementAndGet()
                EventLog.logRepeating("vendor-error ${e.status.code} ${e.status.description}",
                    "collector: vendor GetFrame ERROR ${e.status.code} \"${e.status.description}\"")
                // Errors from the vendor app itself (e.g. "Sample loss") go to the desktop like before.
                // Connection problems between relay and vendor app are ours and are not passed on.
                val transport = e.status.code in setOf(
                    Status.Code.UNAVAILABLE, Status.Code.DEADLINE_EXCEEDED, Status.Code.CANCELLED,
                )
                if (!transport) enqueue(Item.Error(e.status))
                // Never re-ask at once after an error: on 2026-12-08 a lost handle gave 38,000 errors in 2.6 min.
                Thread.sleep(ERROR_PAUSE_MS)
            } catch (e: Exception) {
                errors.incrementAndGet()
                EventLog.log("collector: unexpected error $e")
                Thread.sleep(ERROR_PAUSE_MS)
            }

            val now = Session.monotonicMs()
            if (now - lastStats >= 10_000) {
                val r = responses.get(); val b = bytes.get()
                EventLog.log(
                    "data: %d answers (%.1f/s), %d KB in the last %.0f s; errors so far %d; desktop queue %d KB".format(
                        r - lastResponses, (r - lastResponses) * 1000.0 / (now - lastStats),
                        (b - lastBytes) / 1024, (now - lastStats) / 1000.0, errors.get(), queuedKb(),
                    )
                )
                val perSecond = (r - lastResponses) * 1000.0 / (now - lastStats)
                if (perSecond > 50) EventLog.log("WARNING: asking the vendor app %.0f times per second (normally about 20)".format(perSecond))
                lastStats = now; lastResponses = r; lastBytes = b
            }
        }
    }

    companion object {
        const val EMPTY_ANSWER_PAUSE_MS = 20L
        const val ERROR_PAUSE_MS = 200L
        const val MAX_ANSWER_BYTES = 1 shl 20
    }

    private fun enqueue(item: Item) {
        if (phoneOnly) return
        if (Session.monotonicMs() - lastDesktopTake > desktopAwayMs) {
            if (!desktopAway) {
                desktopAway = true
                EventLog.log("desktop has not asked for data for ${desktopAwayMs / 1000} s: no longer keeping data for it (phone saving continues)")
                queue.clear(); queuedBytes.set(0)
            }
            return
        }
        queue.addLast(item)
        account(item, +1)
        var dropped = 0
        while (queuedBytes.get() > maxQueueBytes) {
            val old = queue.pollFirst() ?: break
            account(old, -1)
            dropped++
        }
        if (dropped > 0) {
            droppedForDesktop += dropped
            EventLog.log("WARNING: desktop queue full, dropped $dropped oldest answers for the desktop (total $droppedForDesktop); phone saving is not affected")
        }
    }

    private fun account(item: Item, sign: Int) {
        if (item is Item.Data) queuedBytes.addAndGet(sign * item.bytes.size.toLong())
    }
}
