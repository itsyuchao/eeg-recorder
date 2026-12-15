package org.eegrecorder

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayOutputStream

class SerialRewriteTest {
    private fun lenField(field: Int, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write((field shl 3) or 2); out.write(payload.size); out.write(payload)
        return out.toByteArray()
    }

    private fun deviceInfo(type: Int, key: String, serial: String): ByteArray {
        val out = ByteArrayOutputStream()
        if (type != 0) { out.write(1 shl 3); out.write(type) }
        out.write(lenField(2, key.toByteArray())); out.write(lenField(3, serial.toByteArray()))
        return out.toByteArray()
    }

    private val real = "EE225-0000000-000001"

    @Test fun getDevicesAddsSuffixAndRoundTrips() {
        // GetDevicesResponse { repeated DeviceInfo DeviceInfoList = 1 } with an unknown trailing field 9 kept intact
        val msg = lenField(1, deviceInfo(7, "usb", real)) + byteArrayOf((9 shl 3).toByte(), 42)
        val toDesktop = Edi.serialToDesktop(msg)
        assertEquals(listOf("$real-PICKME"), Edi.serials(toDesktop))
        assertArrayEquals(lenField(1, deviceInfo(7, "usb", "$real-PICKME")) + byteArrayOf((9 shl 3).toByte(), 42), toDesktop)
        assertArrayEquals(msg, Edi.serialToVendor(toDesktop))
    }

    @Test fun suffixIsNotAddedTwice() {
        val msg = lenField(1, deviceInfo(0, "usb", real))
        assertArrayEquals(Edi.serialToDesktop(msg), Edi.serialToDesktop(Edi.serialToDesktop(msg)))
    }

    @Test fun createDeviceRemovesSuffixOnly() {
        val fromDesktop = lenField(1, deviceInfo(0, "usb", "$real-PICKME"))
        assertArrayEquals(lenField(1, deviceInfo(0, "usb", real)), Edi.serialToVendor(fromDesktop))
        // A request without the suffix passes unchanged.
        val plain = lenField(1, deviceInfo(0, "usb", real))
        assertArrayEquals(plain, Edi.serialToVendor(plain))
    }

    @Test fun twoDevicesBothRewritten() {
        val msg = lenField(1, deviceInfo(0, "usb", real)) + lenField(1, deviceInfo(0, "usb", "EE225-1-2"))
        assertEquals(listOf("$real-PICKME", "EE225-1-2-PICKME"), Edi.serials(Edi.serialToDesktop(msg)))
    }

    @Test fun emptyMessageStaysEmpty() {
        assertArrayEquals(ByteArray(0), Edi.serialToDesktop(ByteArray(0)))
    }
}
