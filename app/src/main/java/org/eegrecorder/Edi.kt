package org.eegrecorder

import io.grpc.MethodDescriptor
import java.io.ByteArrayInputStream
import java.io.InputStream

/**
 * The vendor's gRPC interface (service "EdigRPC.gen.EdigRPC", proto DDE-OP-3755 / APK 2.0.2.1355).
 *
 * Messages are handled as raw bytes: the relay forwards them unchanged, so the desktop sees
 * exactly what the vendor app sent, including fields our proto copy doesn't know about.
 */
object Edi {
    const val SERVICE = "EdigRPC.gen.EdigRPC"
    const val VENDOR_PORT = 3390
    const val LISTEN_PORT = 3391
    const val MDNS_TYPE = "_EdigRPC._tcp"

    /** RPCs whose answer is a stream of messages; all others are one request -> one answer. */
    private val STREAMING = setOf(
        "DeviceManager_DeviceAttach",
        "DeviceManager_DeviceDetach",
        "Amplifier_NotifyEvent",
    )

    /** All 23 RPCs of the service, in proto order. */
    val NAMES = listOf(
        "Controller_CreateDevice",
        "DeviceManager_GetDevices",
        "DeviceManager_DeviceAttach",
        "DeviceManager_DeviceDetach",
        "Amplifier_Dispose",
        "Amplifier_GetDeviceInformation",
        "Amplifier_GetDeviceParameters",
        "Amplifier_GetChannelsAvailable",
        "Amplifier_GetSamplingRatesAvailable",
        "Amplifier_GetModesAvailable",
        "Amplifier_GetRangesAvailable",
        "Amplifier_GetMode",
        "Amplifier_SetMode",
        "Amplifier_GetFrame",
        "Amplifier_GetPower",
        "Amplifier_SetOutputTriggerChannels",
        "Amplifier_SetStimulationParameters",
        "Amplifier_StartOutputTrigger",
        "Amplifier_StopOutputTrigger",
        "Amplifier_StartStimulation",
        "Amplifier_StopStimulation",
        "Amplifier_NotifyEvent",
        "GetState",
    )

    object Bytes : MethodDescriptor.Marshaller<ByteArray> {
        override fun stream(value: ByteArray): InputStream = ByteArrayInputStream(value)
        override fun parse(stream: InputStream): ByteArray = stream.readBytes()
    }

    fun method(name: String): MethodDescriptor<ByteArray, ByteArray> =
        MethodDescriptor.newBuilder(Bytes, Bytes)
            .setType(
                if (name in STREAMING) MethodDescriptor.MethodType.SERVER_STREAMING
                else MethodDescriptor.MethodType.UNARY
            )
            .setFullMethodName(MethodDescriptor.generateFullMethodName(SERVICE, name))
            .build()

    /**
     * The desktop merges devices with the same serial into one list entry. So towards the desktop
     * the recorder shows the amplifier as "<real serial>-PICKME" (the one to pick on the desktop: it goes through
     * the recorder, so the phone keeps a copy), and removes the suffix again in requests going to the remoter.
     * The remoter and the phone's own records always see the real serial. (Was "-R" until 2026-12-08.)
     */
    const val SERIAL_SUFFIX = "-PICKME"

    // DeviceInfo { AmplifierType = 1; Key = 2; Serial = 3 }. In all four messages below,
    // the DeviceInfo (or the list of them) is field 1.
    private fun rewriteSerials(msg: ByteArray, change: (String) -> String): ByteArray =
        Pb.mapLenField(msg, 1) { deviceInfo ->
            Pb.mapLenField(deviceInfo, 3) { serial -> change(String(serial, Charsets.UTF_8)).toByteArray(Charsets.UTF_8) }
        }

    /** Answers to the desktop that carry DeviceInfo: add the suffix. */
    val SERIAL_OUT = setOf(
        "DeviceManager_GetDevices",
        "DeviceManager_DeviceAttach",
        "DeviceManager_DeviceDetach",
        "Amplifier_GetDeviceInformation",
    )

    fun serialToDesktop(msg: ByteArray): ByteArray =
        rewriteSerials(msg) { if (it.endsWith(SERIAL_SUFFIX)) it else it + SERIAL_SUFFIX }

    /** Controller_CreateDevice request from the desktop: remove the suffix. */
    fun serialToVendor(msg: ByteArray): ByteArray =
        rewriteSerials(msg) { it.removeSuffix(SERIAL_SUFFIX) }

    /** Serials in a message (for the log). */
    fun serials(msg: ByteArray): List<String> = try {
        Pb.parse(msg).all(1).mapNotNull { (it as? ByteArray)?.let { di -> Pb.parse(di).bytes(3) } }
            .map { String(it, Charsets.UTF_8) }
    } catch (e: Exception) {
        listOf("(could not decode: $e)")
    }

    private val MODES = mapOf(
        0L to "Disconnect", 1L to "PowerOff", 2L to "Eeg",
        3L to "Impedance", 4L to "OpenLine", 5L to "Idle",
    )

    fun modeName(mode: Long): String = MODES[mode] ?: "Unknown($mode)"

    /** The parts of an Amplifier_SetModeRequest we use. */
    data class ModeInfo(
        val handle: Long,
        val mode: String,
        val rate: Double,
        val channels: Int,
        val bufferSize: Long,
        val dataReadyPercent: Long,
        /** Amplifier channel numbers, in the order of the columns in each frame (StreamParams.ActiveChannels). */
        val activeChannels: List<Int> = emptyList(),
    ) {
        val streaming get() = mode == "Eeg" || mode == "Impedance"
        override fun toString() =
            "handle=$handle mode=$mode rate=${rate}Hz channels=$channels bufferSize=$bufferSize dataReadyPercent=$dataReadyPercent"
    }

    fun parseSetMode(req: ByteArray): ModeInfo {
        val top = Pb.parse(req)
        val sp = top.bytes(3)?.let { Pb.parse(it) }
        return ModeInfo(
            handle = top.long(1),
            mode = modeName(top.long(2)),
            rate = sp?.let { java.lang.Double.longBitsToDouble(it.long(3)) } ?: 0.0,
            channels = sp?.let { f -> f.bytes(1)?.let { Pb.countPackedVarints(it) } ?: f.all(1).size } ?: 0,
            bufferSize = sp?.long(4) ?: 0L,
            dataReadyPercent = sp?.long(5) ?: 0L,
            activeChannels = sp?.let { f ->
                f.bytes(1)?.let { Pb.packedVarints(it) } ?: f.all(1).filterIsInstance<Long>()
            }.orEmpty().map { it.toInt() },
        )
    }

    /** Short readable summary of an Amplifier_SetModeRequest, for the log. */
    fun describeSetMode(req: ByteArray): String = try {
        parseSetMode(req).toString()
    } catch (e: Exception) {
        "(could not decode SetMode: $e)"
    }

    // AmplifierFrameType
    const val FRAME_EEG = 0
    const val FRAME_IMPEDANCE = 1

    /** The parts of an AmplifierFrame we use. Start = amplifier time of the first sample, in ns (null if absent). */
    data class FrameInfo(val type: Int, val rows: Int, val cols: Int, val startNanos: Long?)

    /** Amplifier_GetFrameResponse { repeated AmplifierFrame FrameList = 1 }: the raw frames. */
    fun frameList(response: ByteArray): List<ByteArray> =
        Pb.parse(response).all(1).filterIsInstance<ByteArray>()

    // AmplifierFrame { FrameType = 2; Start = 4 (Timestamp); Matrix = 6 (DoubleMatrix { Cols = 1; Rows = 2 }) }
    fun frameInfo(frame: ByteArray): FrameInfo {
        val f = Pb.parse(frame)
        val matrix = f.bytes(6)?.let { Pb.parse(it) }
        val start = f.bytes(4)?.let {
            val ts = Pb.parse(it)
            ts.long(1) * 1_000_000_000L + ts.long(2)
        }?.takeIf { it > 0 }
        return FrameInfo(
            type = f.long(2).toInt(),
            rows = (matrix?.long(2) ?: 0L).toInt(),
            cols = (matrix?.long(1) ?: 0L).toInt(),
            startNanos = start,
        )
    }
}
