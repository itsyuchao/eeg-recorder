package org.eegrecorder

import io.grpc.CallOptions
import io.grpc.InsecureServerCredentials
import io.grpc.ManagedChannel
import io.grpc.Server
import io.grpc.ServerServiceDefinition
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.okhttp.OkHttpChannelBuilder
import io.grpc.okhttp.OkHttpServerBuilder
import io.grpc.stub.ClientCalls
import io.grpc.stub.ServerCallStreamObserver
import io.grpc.stub.ServerCalls
import io.grpc.stub.StreamObserver
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * End-to-end test on the Mac: fake vendor app <- relay (real code) <- fake desktop.
 * The fake vendor numbers every EEG sample in channel 0, so we can prove nothing is lost or duplicated.
 */
class RelayRecordingTest {

    /** A fake vendor app: same RPC names and message layout as the real one, synthetic data. */
    class FakeVendor {
        @Volatile var mode = "Idle"
        @Volatile var rate = 250.0
        @Volatile var failNext = false
        @Volatile var createdSerial = ""
        /** The amplifier handle handed out; 0 is left out of the message, as protobuf does. */
        @Volatile var handle = 7L
        fun handleField() = if (handle == 0L) ByteArray(0) else Pb.varintField(1, handle)
        val notifyOpened = AtomicInteger()
        val disposed = AtomicInteger()
        /** Like the real vendor app: a cancelled NotifyEvent means "client left", and its handle is dropped. */
        @Volatile var notifyCancelled = false
        private val notifyStreams = CopyOnWriteArrayList<ServerCallStreamObserver<ByteArray>>()
        fun pushEvent(event: ByteArray) = notifyStreams.forEach { it.onNext(event) }
        private var eegCounter = 0L
        private var impCounter = 0L
        private val baseNanos = 1_700_000_000_000_000_000L
        val server: Server

        init {
            val svc = ServerServiceDefinition.builder(Edi.SERVICE)
            fun unary(name: String, f: (ByteArray) -> ByteArray) =
                svc.addMethod(Edi.method(name), ServerCalls.asyncUnaryCall { req, resp ->
                    try { resp.onNext(f(req)); resp.onCompleted() } catch (e: StatusRuntimeException) { resp.onError(e) }
                })
            val deviceInfo = Pb.lenField(2, "usb".toByteArray()) + Pb.lenField(3, "EE225-TEST".toByteArray())
            unary("DeviceManager_GetDevices") { Pb.lenField(1, deviceInfo) }
            unary("Controller_CreateDevice") { req ->
                // Like the real vendor app: a second CreateDevice for an amplifier that is open fails.
                if (createdSerial.isNotEmpty()) throw Status.UNKNOWN.withDescription("Amplifier in use: $createdSerial").asRuntimeException()
                createdSerial = Edi.serials(req).first(); handleField()
            }
            unary("Amplifier_SetMode") { req -> val i = Edi.parseSetMode(req); mode = i.mode; if (i.rate > 0) rate = i.rate; ByteArray(0) }
            unary("Amplifier_Dispose") { disposed.incrementAndGet(); createdSerial = ""; ByteArray(0) }
            unary("Amplifier_GetFrame") { getFrame() }
            svc.addMethod(Edi.method("Amplifier_NotifyEvent"), ServerCalls.asyncServerStreamingCall { _, resp ->
                val o = resp as ServerCallStreamObserver<ByteArray>
                notifyOpened.incrementAndGet()
                notifyStreams.add(o)
                o.setOnCancelHandler { notifyCancelled = true; notifyStreams.remove(o) }
            })
            server = OkHttpServerBuilder.forPort(0, InsecureServerCredentials.create()).addService(svc.build()).build().start()
        }

        private fun getFrame(): ByteArray {
            if (notifyCancelled) throw Status.UNKNOWN.withDescription("not found: amplifier with id 7").asRuntimeException()
            val m = mode
            if (m != "Eeg" && m != "Impedance") return ByteArray(0)
            Thread.sleep(20) // the real vendor app waits until enough samples are ready
            synchronized(this) {
                if (failNext) {
                    failNext = false
                    eegCounter += 5 // samples really lost, like a buffer overflow
                    throw Status.INTERNAL.withDescription("Sample loss because error: sample loss").asRuntimeException()
                }
                val rows = 5; val cols = 2
                val eeg = m == "Eeg"
                val first = if (eeg) eegCounter else impCounter
                val data = ByteBuffer.allocate(rows * cols * 8).order(ByteOrder.LITTLE_ENDIAN)
                for (s in 0 until rows) { data.putDouble((first + s).toDouble()); data.putDouble(0.0) }
                if (eeg) eegCounter += rows else impCounter += rows
                val startNs = baseNanos + (first * 1e9 / rate).toLong()
                val ts = Pb.varintField(1, startNs / 1_000_000_000) + Pb.varintField(2, startNs % 1_000_000_000)
                val matrix = Pb.varintField(1, cols.toLong()) + Pb.varintField(2, rows.toLong()) + Pb.lenField(3, data.array())
                val frame = Pb.varintField(2, if (eeg) 0 else 1) + Pb.lenField(4, ts) + Pb.lenField(6, matrix)
                return Pb.lenField(1, frame)
            }
        }
    }

    private lateinit var root: File
    private lateinit var vendor: FakeVendor
    private lateinit var session: Session
    private lateinit var recorder: Recorder
    private lateinit var relay: RelayServer
    private lateinit var desktop: ManagedChannel

    @Before fun setUp() {
        root = Files.createTempDirectory("eegrec-test").toFile()
        vendor = FakeVendor()
        session = Session(root, "T01", JSONObject().put("test", true), chunkMs = 1_000).also { it.open() }
        // Marker times scaled down for the test: marker 0.2–0.45 s, uncertain up to 0.9 s.
        recorder = Recorder(session, Recorder.Config(minMs = 200, maxMs = 450, uncertainMaxMs = 900))
        relay = RelayServer(0, "127.0.0.1", vendor.server.port, "test-guid", recorder).start()
        RelayState.desktopLost = false
        desktop = OkHttpChannelBuilder.forAddress("127.0.0.1", relay.port).usePlaintext().build()
    }

    @After fun tearDown() {
        desktop.shutdownNow()
        relay.stop()
        vendor.server.shutdownNow()
        root.deleteRecursively()
    }

    private fun call(name: String, req: ByteArray = ByteArray(0)): ByteArray =
        ClientCalls.blockingUnaryCall(desktop, Edi.method(name), CallOptions.DEFAULT.withDeadlineAfter(5, TimeUnit.SECONDS), req)

    private fun handleField() = vendor.handleField()

    private fun setMode(mode: Int, rate: Double = 250.0) {
        val sp = Pb.lenField(1, byteArrayOf(0, 1, 2)) + // packed ActiveChannels 0,1,2
            Pb.fixed64Field(3, java.lang.Double.doubleToRawLongBits(rate)) +
            Pb.varintField(4, (rate * 5).toLong()) + Pb.varintField(5, 1)
        call("Amplifier_SetMode", handleField() + Pb.varintField(2, mode.toLong()) + Pb.lenField(3, sp))
    }

    /** Channel-0 values (the sample numbers) of all EEG frames in a GetFrame answer or a list of frames. */
    private fun eegCounters(frames: List<ByteArray>): List<Long> = frames.flatMap { f ->
        val info = Edi.frameInfo(f)
        if (info.type != Edi.FRAME_EEG) return@flatMap emptyList()
        val data = Pb.parse(Pb.parse(f).bytes(6)!!).bytes(3)!!
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        (0 until info.rows).map { s -> buf.getDouble(s * info.cols * 8).toLong() }
    }

    private fun savedFrames(file: File) = Pb.readDelimited(file.readBytes())

    @Test fun fullSessionSavesOnlyTheRecordingAndDesktopGetsEverything() {
        // Fake desktop: device list and setup, as seen in the real desktop's log.
        val devices = call("DeviceManager_GetDevices")
        assertEquals(listOf("EE225-TEST-PICKME"), Edi.serials(devices))
        call("Controller_CreateDevice", devices)
        assertEquals("EE225-TEST", vendor.createdSerial)

        // The desktop asks for data continuously in its own thread, like the real one (about 20/s).
        val desktopEeg = Collections.synchronizedList(ArrayList<Long>())
        val desktopErrors = Collections.synchronizedList(ArrayList<String>())
        val polling = java.util.concurrent.atomic.AtomicBoolean(true)
        val paused = java.util.concurrent.atomic.AtomicBoolean(false)
        val poller = Thread {
            while (polling.get()) {
                if (paused.get()) { Thread.sleep(10); continue }
                try {
                    val r = call("Amplifier_GetFrame", handleField())
                    desktopEeg.addAll(eegCounters(Edi.frameList(r)))
                } catch (e: StatusRuntimeException) {
                    desktopErrors.add(e.status.description ?: "")
                }
            }
        }.apply { start() }

        val EEG = 2; val IMP = 3; val IDLE = 5
        setMode(EEG); Thread.sleep(600)            // preview
        setMode(IMP); Thread.sleep(1_200)          // normal impedance check: too long for a marker
        setMode(EEG); Thread.sleep(400)            // preview
        setMode(IMP); Thread.sleep(300)            // START marker
        setMode(EEG); Thread.sleep(800)            // recording ...
        paused.set(true); Thread.sleep(700); paused.set(false) // desktop stops asking for 0.7 s (Wi-Fi gap)
        Thread.sleep(300)
        vendor.failNext = true; Thread.sleep(700)  // vendor reports one sample loss (5 samples really lost)
        setMode(IMP); Thread.sleep(300)            // END marker
        setMode(EEG); Thread.sleep(400)            // preview
        setMode(IDLE); Thread.sleep(300)
        polling.set(false); poller.join()
        recorder.stop("test finished")
        session.close()
        EventLog.flush()

        // 1. Exactly one recording, with the agreed file layout.
        val names = session.dir.list()!!.sorted()
        val id = session.id
        val eegFiles = names.filter { it.startsWith("${id}_R01_eeg_") }
        assertTrue("files: $names", "${id}_R01_imp-start.pb" in names && "${id}_R01_imp-end.pb" in names)
        assertTrue("3 or 4 one-second EEG files expected: $eegFiles", eegFiles.size in 3..4)
        assertTrue("no second recording: $names", names.none { it.contains("_R02_") })
        assertTrue("no .part left: $names", names.none { it.endsWith(".part") })
        assertTrue(File(session.dir, "${id}_events.log").length() > 0)

        // 2. Saved EEG: in order, no duplicates, exactly one gap of 5 samples (the vendor's sample loss).
        val saved = eegFiles.flatMap { eegCounters(savedFrames(File(session.dir, it))) }
        val steps = saved.zipWithNext { a, b -> b - a }
        assertTrue("saved samples must be in order: ${steps.filter { it != 1L }}", steps.all { it == 1L || it == 6L })
        assertEquals("one real gap in the saved data", 1, steps.count { it == 6L })

        // 3. Nothing from the previews: the recording starts after the first preview data and ends before the last.
        val allEeg = desktopEeg.toList()
        assertTrue(saved.first() > allEeg.first())
        assertTrue(saved.last() < allEeg.last())

        // 4. The desktop got every sample (the 0.7 s pause cost nothing), plus the vendor's error, passed on.
        val desktopSteps = allEeg.zipWithNext { a, b -> b - a }
        assertTrue("desktop samples in order: ${desktopSteps.filter { it != 1L }}", desktopSteps.all { it == 1L || it == 6L })
        assertEquals(1, desktopSteps.count { it == 6L })
        assertEquals(listOf("Sample loss because error: sample loss"), desktopErrors.toList())

        // 5. Marker files hold impedance frames; session.json describes the recording.
        assertTrue(savedFrames(File(session.dir, "${id}_R01_imp-start.pb")).isNotEmpty())
        assertTrue(savedFrames(File(session.dir, "${id}_R01_imp-end.pb")).isNotEmpty())
        val json = JSONObject(File(session.dir, "${id}_session.json").readText())
        val rec = json.getJSONArray("recordings").getJSONObject(0)
        assertEquals(1, json.getJSONArray("recordings").length())
        assertEquals("end marker", rec.getString("endReason"))
        assertEquals(false, rec.getBoolean("uncertain"))
        assertEquals(1, rec.getInt("possibleGaps"))
        assertEquals(5, rec.getInt("possibleGapSamples"))
        assertEquals(saved.size.toLong(), rec.getLong("samples"))
        assertEquals("[0,1,2]", rec.getJSONObject("settings").getJSONArray("activeChannels").toString())
        println("EVENTS-LOG-START\n" + File(session.dir, "${id}_events.log").readText() + "EVENTS-LOG-END")
        println("saved ${saved.size} samples in ${eegFiles.size} EEG files; desktop got ${allEeg.size} samples; files: $names")
    }

    @Test fun emptyAnswersDoNotSpin() {
        // The fake vendor is in Idle: GetFrame answers at once with no data.
        val ch = OkHttpChannelBuilder.forAddress("127.0.0.1", vendor.server.port).usePlaintext().build()
        val c = Collector(ch, onResponse = {})
        c.start(7)
        Thread.sleep(1_000)
        c.close()
        ch.shutdownNow()
        val n = c.responses.get()
        println("empty answers in 1 s: $n")
        assertTrue("expected at most ~50 requests per second, got $n", n in 5..60)
    }

    /** Opens a NotifyEvent from a desktop channel; received notifications go into the returned queue. */
    private fun openNotify(ch: ManagedChannel): LinkedBlockingQueue<ByteArray> {
        val got = LinkedBlockingQueue<ByteArray>()
        ClientCalls.asyncServerStreamingCall(
            ch.newCall(Edi.method("Amplifier_NotifyEvent"), CallOptions.DEFAULT), handleField(),
            object : StreamObserver<ByteArray> {
                override fun onNext(v: ByteArray) { got.add(v) }
                override fun onError(t: Throwable) {}
                override fun onCompleted() {}
            })
        return got
    }

    @Test fun desktopLeavingDoesNotEndThePhonesNotifyEventOrRecording() {
        call("Controller_CreateDevice", call("DeviceManager_GetDevices"))
        setMode(2) // EEG
        // Desktop 1 opens NotifyEvent, receives a notification, then vanishes (Wi-Fi drop).
        val wifi = OkHttpChannelBuilder.forAddress("127.0.0.1", relay.port).usePlaintext().build()
        val got1 = openNotify(wifi)
        val t0 = System.currentTimeMillis()
        while (vendor.notifyOpened.get() == 0 && System.currentTimeMillis() - t0 < 3_000) Thread.sleep(10)
        val modeChange = Pb.varintField(1, 1)
        vendor.pushEvent(modeChange)
        assertTrue(got1.poll(2, TimeUnit.SECONDS)!!.contentEquals(modeChange))
        wifi.shutdownNow()
        Thread.sleep(300)
        assertFalse("the vendor's NotifyEvent must stay open when the desktop leaves", vendor.notifyCancelled)
        assertTrue("streaming, so the desktop is reported lost", RelayState.desktopLost)
        assertTrue(EventLog.recent(50).any { it.message.startsWith("desktop connection lost") })

        // The phone keeps collecting without errors.
        val before = relay.collector.responses.get()
        Thread.sleep(300)
        assertTrue(relay.collector.responses.get() > before)
        assertEquals(0L, relay.collector.errors.get())

        // The desktop comes back: its NotifyEvent joins the phone's open one (no second one at the vendor).
        val got2 = openNotify(desktop)
        Thread.sleep(200)
        val powerChange = Pb.varintField(1, 2)
        vendor.pushEvent(powerChange)
        assertTrue(got2.poll(2, TimeUnit.SECONDS)!!.contentEquals(powerChange))
        assertEquals(1, vendor.notifyOpened.get())

        // Releasing the amplifier closes the phone's NotifyEvent on purpose.
        setMode(5) // Idle
        call("Amplifier_Dispose", handleField())
        Thread.sleep(300)
        assertTrue(vendor.notifyCancelled)
    }

    @Test fun desktopRetryingIsLoggedBrieflyAndRecordingContinues() {
        val t0 = System.currentTimeMillis()
        call("Controller_CreateDevice", call("DeviceManager_GetDevices"))
        setMode(2) // EEG
        Thread.sleep(200)
        var refused = 0
        repeat(20) {
            try { call("Controller_CreateDevice", call("DeviceManager_GetDevices")) } catch (e: StatusRuntimeException) {
                assertTrue(e.status.description!!.startsWith("Amplifier in use")) // vendor's answer, unchanged
                refused++
            }
        }
        assertEquals(20, refused)
        val before = relay.collector.responses.get()
        Thread.sleep(300)
        assertTrue("the phone keeps collecting", relay.collector.responses.get() > before)
        val log = EventLog.recent(300).filter { it.timeMs >= t0 }.map { it.message } // EventLog is shared by all tests
        assertEquals(1, log.count { it.startsWith("desktop tried to reconnect") })
        assertEquals(1, log.count { it.contains("ERROR UNKNOWN \"Amplifier in use") })
        val screen = log.mapNotNull { ScreenLog.summarize(it) }.map { it.title }
        assertEquals(0, screen.count { it.startsWith("Desktop") }) // shown in the banner instead
        assertTrue(RelayState.desktopLost)
        val errs = log.filter { ScreenLog.summarize(it)?.title == "Error" }
        assertEquals(errs.toString(), 0, errs.size)
    }

    @Test fun stopOnThePhoneReleasesTheAmplifierLikeTheDesktop() {
        call("Controller_CreateDevice", call("DeviceManager_GetDevices"))
        setMode(5) // the desktop's Idle at connect (kept to reuse on Stop)
        setMode(2) // EEG
        Thread.sleep(200)
        relay.stop()
        assertEquals("Idle", vendor.mode)
        assertEquals(1, vendor.disposed.get())
    }

    @Test fun stopDuringARecordingSavesAnEndImpedanceCheck() = stopWithEndCheck()

    /** 2026-12-14: after a remoter restart the handle was 0, and Stop skipped the end check and the release. */
    @Test fun stopWithHandleZeroAlsoChecksAndReleases() { vendor.handle = 0; stopWithEndCheck() }

    private fun stopWithEndCheck() {
        call("Controller_CreateDevice", call("DeviceManager_GetDevices"))
        setMode(5); setMode(2); Thread.sleep(200)           // Idle, EEG
        setMode(3); Thread.sleep(300); setMode(2)           // start marker (0.3 s in this test's scaled rules)
        Thread.sleep(300)
        assertTrue(recorder.current != null)
        relay.endImpedanceCheck()                           // Stop on the phone: 3 s impedance with the desktop's settings
        relay.stop()
        assertEquals("Idle", vendor.mode)
        assertEquals(1, vendor.disposed.get())
        session.close()
        val id = session.id
        assertTrue(savedFrames(File(session.dir, "${id}_R01_imp-end.pb")).isNotEmpty())
        val rec = JSONObject(File(session.dir, "${id}_session.json").readText()).getJSONArray("recordings").getJSONObject(0)
        assertEquals(Recorder.PHONE_END, rec.getString("endReason"))
        assertEquals("phone check", rec.getJSONObject("endMarker").getString("kind"))
    }

    @Test fun longImpedanceIsUncertainMarkerAndIdleEndsRecording() {
        call("Controller_CreateDevice", call("DeviceManager_GetDevices"))
        val EEG = 2; val IMP = 3; val IDLE = 5
        setMode(EEG); Thread.sleep(200)
        setMode(IMP); Thread.sleep(650)  // between 0.45 and 0.9 s: uncertain marker -> still starts a recording
        setMode(EEG); Thread.sleep(500)
        setMode(IDLE); Thread.sleep(200) // desktop goes to Idle without an end marker
        recorder.stop("test finished")
        session.close()
        val json = JSONObject(File(session.dir, "${session.id}_session.json").readText())
        val rec = json.getJSONArray("recordings").getJSONObject(0)
        assertEquals(true, rec.getBoolean("uncertain"))
        assertEquals(true, rec.getBoolean("endedWithoutEndMarker"))
        assertTrue(rec.getString("endReason").contains("Idle"))
        assertTrue(rec.getLong("samples") > 0)
    }
}
