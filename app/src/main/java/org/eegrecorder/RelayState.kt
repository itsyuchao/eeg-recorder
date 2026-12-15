package org.eegrecorder

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Live numbers for the status screen. */
object RelayState {
    @Volatile var running = false
    @Volatile var guid = ""
    @Volatile var mdnsName = "(not registered)"
    @Volatile var lastMode = "?"
    @Volatile var vendorReachable: Boolean? = null
    @Volatile var sessionId = ""
    @Volatile var sessionDir = ""
    @Volatile var recorder: Recorder? = null
    @Volatile var collector: Collector? = null

    val calls = AtomicLong()
    val getFrames = AtomicLong()
    val getFrameBytes = AtomicLong()
    val errors = AtomicLong()

    /**
     * Desktop computer (IP, without the TCP port) -> time of its last request (monotonic ms).
     * By IP: after a Wi-Fi drop the desktop opens a new connection from a new port, but it is the same desktop.
     */
    val peers = ConcurrentHashMap<String, Long>()
    /** The desktop's connection died while the amplifier was streaming (shown in the banner until Stop). */
    @Volatile var desktopLost = false
    /** The remoter reported the amplifier unplugged (cleared when the desktop opens it again). */
    @Volatile var ampUnplugged = false
    /** Stop pressed: the end impedance check is running. */
    @Volatile var stopping = false
    /** Desktop computer (IP) -> the connection (IP:port) it used last; a change means it reconnected. */
    val peerPorts = ConcurrentHashMap<String, MutableSet<String>>()

    fun noteCall(peer: String) {
        calls.incrementAndGet()
        val ip = peer.removePrefix("/").substringBeforeLast(':')
        peers[ip] = Session.monotonicMs()
        peerPorts.getOrPut(ip) { ConcurrentHashMap.newKeySet() }.add(peer)
    }

    fun reset() {
        calls.set(0); getFrames.set(0); getFrameBytes.set(0); errors.set(0)
        peers.clear(); peerPorts.clear(); desktopLost = false; ampUnplugged = false; stopping = false; lastMode = "?"; mdnsName = "(not registered)"
        sessionId = ""; sessionDir = ""; recorder = null; collector = null
    }
}
