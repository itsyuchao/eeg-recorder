package org.eegrecorder

import io.grpc.CallOptions
import io.grpc.ClientCall
import io.grpc.Context
import io.grpc.ForwardingServerCall
import io.grpc.Grpc
import io.grpc.HandlerRegistry
import io.grpc.InsecureServerCredentials
import io.grpc.ManagedChannel
import io.grpc.Metadata
import io.grpc.MethodDescriptor
import io.grpc.Server
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import io.grpc.ServerInterceptors
import io.grpc.ServerMethodDefinition
import io.grpc.ServerServiceDefinition
import io.grpc.Status
import io.grpc.okhttp.OkHttpChannelBuilder
import io.grpc.okhttp.OkHttpServerBuilder
import io.grpc.stub.ClientCalls
import io.grpc.stub.ServerCallStreamObserver
import io.grpc.stub.ServerCalls
import io.grpc.stub.StreamObserver
import java.util.concurrent.TimeUnit

/**
 * The relay between the desktop (port 3391) and the vendor app (127.0.0.1:3390).
 *
 * - Every request is forwarded unchanged, as raw bytes, and every answer/error is passed back unchanged,
 *   except:
 *   - GetState is answered locally with this relay's own ID (the one it announces via mDNS);
 *   - the amplifier's serial is shown to the desktop as "<serial>-PICKME" (see Edi.SERIAL_SUFFIX);
 *   - GetFrame: while the amplifier streams, the phone's [Collector] asks the vendor app for data
 *     itself, and the desktop's GetFrame is answered from what the phone already collected.
 *   - NotifyEvent: the phone holds this stream to the vendor app itself (see [serveNotify]).
 * - SetMode is also passed to the [Recorder], which decides what the phone saves.
 */
const val END_CHECK_MS = 3_000L

class RelayServer(
    private val listenPort: Int,
    vendorHost: String,
    vendorPort: Int,
    private val guid: String,
    private val recorder: Recorder?,
) {
    private val maxMessage = 64 shl 20 // GetFrame answers can be large

    private val vendor: ManagedChannel = OkHttpChannelBuilder.forAddress(vendorHost, vendorPort)
        .usePlaintext()
        .maxInboundMessageSize(maxMessage)
        .build()

    val collector = Collector(vendor, onResponse = ::toRecorder)

    private var server: Server? = null

    /** The amplifier handle the recorder holds at the remoter (from CreateDevice), until Dispose. */
    @Volatile private var heldHandle: Long? = null
    /** The desktop's own SetMode Idle request (sent when it connects), reused to release the amplifier on Stop. */
    @Volatile private var desktopIdleRequest: ByteArray? = null
    /** The desktop's own SetMode Impedance request (its start marker), reused for the end check on Stop. */
    @Volatile private var desktopImpedanceRequest: ByteArray? = null

    /** The port actually listened on (useful when started with port 0 in tests). */
    val port: Int get() = server?.port ?: -1

    fun start(): RelayServer {
        val service = ServerServiceDefinition.builder(Edi.SERVICE)
        for (name in Edi.NAMES) {
            val m = Edi.method(name)
            val handler: ServerCallHandler<ByteArray, ByteArray> = when {
                name == "GetState" -> getState()
                name == "Amplifier_GetFrame" ->
                    ServerCalls.asyncUnaryCall { req, resp -> serveFrame(m, req, resp) }
                name == "Amplifier_NotifyEvent" ->
                    ServerCalls.asyncServerStreamingCall { req, resp -> serveNotify(m, req, resp) }
                m.type == MethodDescriptor.MethodType.UNARY ->
                    ServerCalls.asyncUnaryCall { req, resp -> forward(m, req, resp) }
                else ->
                    ServerCalls.asyncServerStreamingCall { req, resp -> forward(m, req, resp) }
            }
            service.addMethod(m, handler)
        }

        server = OkHttpServerBuilder.forPort(listenPort, InsecureServerCredentials.create())
            .addService(ServerInterceptors.intercept(service.build(), CallLogger()))
            .fallbackHandlerRegistry(UnknownMethodLogger())
            // Asks for the remoter's keepalive (ping every 1 s, give up after 1 s), but grpc-java raises the ping
            // time to its minimum of 10 s: a silent desktop is noticed after about 11 s (remoter: about 2 s).
            // So Wi-Fi breaks up to about 10 s don't end the desktop's connection (measured 2026-12-08: 11 s).
            .keepAliveTime(1, TimeUnit.SECONDS)
            .keepAliveTimeout(1, TimeUnit.SECONDS)
            // Never punish the desktop for pinging often (the vendor app allows it too).
            .permitKeepAliveTime(100, TimeUnit.MILLISECONDS)
            .permitKeepAliveWithoutCalls(true)
            .maxInboundMessageSize(maxMessage)
            .build()
            .start()
        return this
    }

    fun stop() {
        collector.close()
        releaseAmplifier()
        endNotify("relay stopped")
        server?.shutdownNow()
        vendor.shutdownNow()
        server = null
    }

    /** Every vendor GetFrame answer: each frame goes to the recorder. */
    private fun toRecorder(response: ByteArray) {
        val r = recorder ?: return
        for (frame in Edi.frameList(response)) r.onFrame(frame, Edi.frameInfo(frame))
    }

    /** GetStateResponse { string Id = 1 } with our own ID. */
    private fun getState(): ServerCallHandler<ByteArray, ByteArray> =
        ServerCalls.asyncUnaryCall { _, resp ->
            resp.onNext(Pb.string(1, guid))
            resp.onCompleted()
        }

    /** The desktop's GetFrame: from the phone's queue while streaming, otherwise forwarded as before. */
    private fun serveFrame(m: MethodDescriptor<ByteArray, ByteArray>, req: ByteArray, resp: StreamObserver<ByteArray>) {
        if (!collector.servingDesktop && !collector.hasQueued()) {
            forward(m, req, resp)
            return
        }
        when (val item = collector.takeForDesktop(if (collector.servingDesktop) 1_000 else 0)) {
            null -> { resp.onNext(ByteArray(0)); resp.onCompleted() } // no data within 1 s: an empty answer
            is Collector.Item.Data -> {
                RelayState.getFrames.incrementAndGet()
                RelayState.getFrameBytes.addAndGet(item.bytes.size.toLong())
                resp.onNext(item.bytes); resp.onCompleted()
            }
            is Collector.Item.Error -> resp.onError(item.status.asRuntimeException())
        }
    }

    private fun forward(m: MethodDescriptor<ByteArray, ByteArray>, original: ByteArray, resp: StreamObserver<ByteArray>) {
        val name = m.bareMethodName ?: m.fullMethodName
        var req = original
        var onSuccess: (() -> Unit)? = null
        var onFailure: (() -> Unit)? = null
        var onCreated: ((ByteArray) -> Unit)? = null

        when (name) {
            "Controller_CreateDevice" -> {
                req = rewriteOrKeep(original, Edi::serialToVendor)
                if (collector.active) {
                    // No reconnecting (user decision 2026-12-08): the phone keeps the amplifier and records on;
                    // the remoter answers "Amplifier in use", which goes back to the desktop unchanged.
                    RelayState.desktopLost = true
                    EventLog.logRepeating("reconnect", "desktop tried to reconnect during streaming: refused by the remoter (amplifier in use)")
                } else {
                    EventLog.log("  CreateDevice serial ${Edi.serials(original)} -> to vendor as ${Edi.serials(req)}")
                    onCreated = { answer ->
                        heldHandle = try { Pb.parse(answer).long(1) } catch (e: Exception) { null }
                        RelayState.ampUnplugged = false
                    }
                }
            }
            "Amplifier_SetMode" -> {
                val info = try { Edi.parseSetMode(original) } catch (e: Exception) { null }
                if (info == null) {
                    EventLog.log("WARNING: could not decode SetMode; phone saving may miss this change")
                } else {
                    RelayState.lastMode = info.mode
                    recorder?.onSetMode(info)
                    if (info.mode == "Impedance") desktopImpedanceRequest = original
                    if (info.streaming) {
                        collector.expectStreaming() // before forwarding: see Collector.servingDesktop
                        onSuccess = { collector.start(info.handle) }
                        onFailure = { collector.streamingFailed() }
                    } else {
                        if (info.mode == "Idle") desktopIdleRequest = original
                        // Stop polling *before* the mode change, so no data request is left waiting in Idle.
                        collector.stop("mode ${info.mode}")
                    }
                }
            }
            "Amplifier_Dispose" -> {
                collector.stop("Dispose")
                recorder?.stop("amplifier released (Dispose)")
                onSuccess = {
                    endNotify("amplifier released (Dispose)", handleOf(original))
                    if (heldHandle == handleOf(original)) heldHandle = null
                }
            }
        }

        // Keep the desktop's deadline, if it set one.
        var options = CallOptions.DEFAULT
        Context.current().deadline?.let { options = options.withDeadline(it) }
        val call = vendor.newCall(m, options)

        val downstream = resp as ServerCallStreamObserver<ByteArray>
        downstream.setOnCancelHandler { call.cancel("desktop cancelled or disconnected", null) }

        val upstream = object : StreamObserver<ByteArray> {
            override fun onNext(value: ByteArray) {
                var out = value
                if (name in Edi.SERIAL_OUT) {
                    out = rewriteOrKeep(value, Edi::serialToDesktop)
                    EventLog.log("  $name serial ${Edi.serials(value)} -> to desktop as ${Edi.serials(out)}")
                }
                if (name == "DeviceManager_DeviceDetach") {
                    RelayState.ampUnplugged = true
                    EventLog.log("amplifier unplugged (reported by the remoter)")
                    collector.stop("amplifier detached")
                    recorder?.stop("amplifier detached")
                }
                onCreated?.invoke(value)
                if (name == "Amplifier_GetFrame") {
                    RelayState.getFrames.incrementAndGet()
                    RelayState.getFrameBytes.addAndGet(value.size.toLong())
                }
                if (!downstream.isCancelled) downstream.onNext(out)
            }

            override fun onError(t: Throwable) {
                onFailure?.invoke()
                // Pass the vendor's error (code and message) on unchanged.
                if (!downstream.isCancelled) downstream.onError(t)
            }

            override fun onCompleted() {
                onSuccess?.invoke()
                if (!downstream.isCancelled) downstream.onCompleted()
            }
        }

        if (m.type == MethodDescriptor.MethodType.UNARY) {
            ClientCalls.asyncUnaryCall(call, req, upstream)
        } else {
            ClientCalls.asyncServerStreamingCall(call, req, upstream)
        }
    }

    // ---- NotifyEvent ------------------------------------------------------------------------------------------
    // The vendor app treats the end of a client's NotifyEvent stream as "this client has left": it then drops
    // that client's amplifier handle ("abandoning ... kicking" in its log), and every GetFrame fails with
    // "not found: amplifier with id N". When the desktop's NotifyEvent was simply forwarded, a Wi-Fi drop
    // cancelled it and so ended the phone recording too (a test session on 2026-12-08).
    // So the phone opens one NotifyEvent per amplifier handle to the vendor app (when the desktop first asks,
    // as before) and keeps it open until that handle is released (Dispose) or the relay stops. The desktop's
    // NotifyEvent calls get the vendor's notifications from it, unchanged; a desktop that leaves only ends its own call.

    private class Notify(val call: ClientCall<ByteArray, ByteArray>) {
        val desktops = mutableListOf<ServerCallStreamObserver<ByteArray>>()
    }
    private val notifyByHandle = HashMap<Long, Notify>() // guarded by itself

    private fun handleOf(req: ByteArray) = try { Pb.parse(req).long(1) } catch (e: Exception) { 0L }

    private fun serveNotify(m: MethodDescriptor<ByteArray, ByteArray>, req: ByteArray, resp: StreamObserver<ByteArray>) {
        val desktop = resp as ServerCallStreamObserver<ByteArray>
        val handle = handleOf(req)
        synchronized(notifyByHandle) {
            val open = notifyByHandle[handle]
            if (open != null) {
                open.desktops.add(desktop)
                EventLog.log("desktop NotifyEvent (handle $handle): joined the phone's open NotifyEvent")
            } else {
                EventLog.log("NotifyEvent (handle $handle): the phone opens its own to the vendor app and keeps it open")
                // Created and started outside the desktop call's context: gRPC would otherwise cancel it
                // as soon as the desktop's call ends.
                val outer = Context.ROOT.attach()
                try {
                    val n = Notify(vendor.newCall(m, CallOptions.DEFAULT))
                    n.desktops.add(desktop)
                    notifyByHandle[handle] = n
                    ClientCalls.asyncServerStreamingCall(n.call, req, object : StreamObserver<ByteArray> {
                        override fun onNext(value: ByteArray) = toDesktops(n, end = false) { it.onNext(value) }
                        override fun onError(t: Throwable) {
                            EventLog.log("NotifyEvent (handle $handle) from the vendor app ended: ${Status.fromThrowable(t)}")
                            synchronized(notifyByHandle) { notifyByHandle.remove(handle, n) }
                            toDesktops(n, end = true) { it.onError(t) }
                        }
                        override fun onCompleted() {
                            EventLog.log("NotifyEvent (handle $handle) from the vendor app ended")
                            synchronized(notifyByHandle) { notifyByHandle.remove(handle, n) }
                            toDesktops(n, end = true) { it.onCompleted() }
                        }
                    })
                } finally {
                    Context.ROOT.detach(outer)
                }
            }
        }
        desktop.setOnCancelHandler {
            synchronized(notifyByHandle) { notifyByHandle[handle]?.desktops?.remove(desktop) }
            if (collector.active) {
                // gRPC found the desktop's connection dead (about 11 s of silence): no reconnecting, say what to do.
                RelayState.desktopLost = true
                EventLog.log("desktop connection lost (no data for ${collector.secondsSinceDesktop()} s); the phone keeps recording")
            } else {
                EventLog.log("desktop's NotifyEvent ended; the phone keeps its own to the remoter open")
            }
        }
    }

    /** Passes one notification (or the end) to the desktop NotifyEvent calls of [n] that are still open. */
    private fun toDesktops(n: Notify, end: Boolean, send: (ServerCallStreamObserver<ByteArray>) -> Unit) {
        val targets = synchronized(notifyByHandle) { n.desktops.toList().also { if (end) n.desktops.clear() } }
        for (d in targets) {
            try { if (!d.isCancelled) send(d) } catch (e: Exception) { /* that desktop call just closed */ }
        }
    }

    /** Deliberately closes the phone's NotifyEvent for [handle], or all of them (relay stops). */
    private fun endNotify(reason: String, handle: Long? = null) {
        val ending = synchronized(notifyByHandle) {
            val keys = if (handle == null) notifyByHandle.keys.toList() else listOf(handle)
            keys.mapNotNull { notifyByHandle.remove(it) }
        }
        for (n in ending) {
            EventLog.log("NotifyEvent to the vendor app closed ($reason)")
            n.call.cancel(reason, null)
        }
    }

    /**
     * Stop on the phone during a recording: a 3 s impedance check with the desktop's own impedance settings, saved as
     * the recording's imp-end (electrode quality at the end of every run, like the desktop's end marker).
     * Blocks about 5 s: call it off the main thread, before [stop].
     */
    fun endImpedanceCheck() {
        val rec = recorder ?: return
        if (rec.current == null || !collector.active) return
        val h = heldHandle
        val req = desktopImpedanceRequest?.takeIf { h != null && handleOf(it) == h }
        if (req == null) {
            EventLog.log("stop: no end impedance check (the desktop's impedance settings are not known)")
            return
        }
        collector.phoneOnly() // the desktop gets nothing more: it would not expect impedance data now
        EventLog.log("stop: end impedance check by the phone (${END_CHECK_MS / 1000} s) ...")
        try {
            ClientCalls.blockingUnaryCall(vendor, Edi.method("Amplifier_SetMode"),
                CallOptions.DEFAULT.withDeadlineAfter(5, TimeUnit.SECONDS), req)
        } catch (e: Exception) {
            EventLog.log("stop: end impedance check failed, switching to impedance: $e")
            return
        }
        rec.beginPhoneImpedance()
        Thread.sleep(END_CHECK_MS)
        rec.endWithPhoneImpedance()
    }

    /**
     * Like the desktop when it finishes: SetMode Idle (the amplifier stops streaming and charging is enabled again),
     * then Dispose. Without this the remoter only "kicks" the handle and leaves the amplifier as it was.
     */
    private fun releaseAmplifier() {
        val h = heldHandle ?: return
        heldHandle = null
        val idle = desktopIdleRequest?.takeIf { handleOf(it) == h }
            ?: (Pb.varintField(1, h) + Pb.varintField(2, 5)) // { AmplifierHandle, Mode = Idle }
        for ((name, req) in listOf("Amplifier_SetMode" to idle, "Amplifier_Dispose" to Pb.varintField(1, h))) {
            try {
                ClientCalls.blockingUnaryCall(vendor, Edi.method(name), CallOptions.DEFAULT.withDeadlineAfter(2, TimeUnit.SECONDS), req)
                EventLog.log("stop: ${name.substringAfter('_')} sent to the remoter (handle $h)")
            } catch (e: Exception) {
                EventLog.log("stop: ${name.substringAfter('_')} to the remoter failed: $e")
            }
        }
    }

    /** If a message can't be rewritten, log it loudly and pass the original on unchanged. */
    private fun rewriteOrKeep(msg: ByteArray, rewrite: (ByteArray) -> ByteArray): ByteArray = try {
        rewrite(msg)
    } catch (e: Exception) {
        EventLog.log("WARNING: could not rewrite serial, passing message unchanged: $e")
        msg
    }

    /**
     * Logs every request: who, which RPC, result, duration.
     * GetFrame (about 20/s) and GetState (1/s, the desktop's "are you there?") are only counted;
     * GetState is logged the first time per desktop. Errors are always logged.
     */
    private class CallLogger : ServerInterceptor {
        private val getStateSeen: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

        override fun <Q, R> interceptCall(
            call: ServerCall<Q, R>,
            headers: Metadata,
            next: ServerCallHandler<Q, R>,
        ): ServerCall.Listener<Q> {
            val method = call.methodDescriptor.bareMethodName ?: call.methodDescriptor.fullMethodName
            val peer = call.attributes.get(Grpc.TRANSPORT_ATTR_REMOTE_ADDR)?.toString() ?: "?"
            val quiet = method == "Amplifier_GetFrame" ||
                (method == "GetState" && !getStateSeen.add(peer.substringBeforeLast(':')))
            // Only one CreateDevice per desktop is normal; a retry loop is shown in summary.
            val repeating = method == "Controller_CreateDevice"
            val t0 = System.nanoTime()
            RelayState.noteCall(peer)
            if (repeating) EventLog.logRepeating("req $method", "$peer -> $method")
            else if (!quiet) EventLog.log("$peer -> $method")

            val logged = object : ForwardingServerCall.SimpleForwardingServerCall<Q, R>(call) {
                override fun close(status: Status, trailers: Metadata) {
                    val ms = (System.nanoTime() - t0) / 1_000_000
                    if (!status.isOk) {
                        RelayState.errors.incrementAndGet()
                        EventLog.logRepeating("err $method ${status.code} ${status.description}",
                            "$peer <- $method ERROR ${status.code} \"${status.description}\" after ${ms} ms")
                    } else if (!quiet) {
                        EventLog.log("$peer <- $method OK ${ms} ms")
                    }
                    super.close(status, trailers)
                }
            }
            return next.startCall(logged, headers)
        }
    }

    /** A request for an RPC we don't know: log it loudly so we can add it. */
    private class UnknownMethodLogger : HandlerRegistry() {
        override fun lookupMethod(methodName: String, authority: String?): ServerMethodDefinition<*, *>? {
            EventLog.log("UNKNOWN RPC requested by desktop: $methodName (answered UNIMPLEMENTED)")
            return null
        }
    }
}
