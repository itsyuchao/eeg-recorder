package org.eegrecorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

class ScreenLogTest {
    private fun s(msg: String) = ScreenLog.summarize(msg)?.let { "${it.title} | ${it.detail} | ${it.kind}" }

    @Test fun shortLines() {
        assertEquals("Start marker | 3.02 s impedance | GOOD", s("impedance lasted 3016 ms: START marker"))
        assertEquals("End marker | 4.10 s impedance (uncertain) | GOOD", s("impedance lasted 4100 ms: END uncertain marker"))
        assertEquals("Impedance check | 25.1 s, not a marker | NORMAL",
            s("impedance lasted 25089 ms: not a marker (longer than 8000 ms, a normal impedance check)"))
        assertEquals("R01 saved | 57.2 s, no gaps | GOOD",
            s("R01: recording ended (end marker): 14307 samples = 57.2 s, 1184 frames, possible gaps 0"))
        assertEquals("R02 saved | 3.0 s, no gaps\nno end marker: mode changed to Idle | BAD",
            s("R02: recording ended (ended without end marker: mode changed to Idle): 750 samples = 3.0 s, 60 frames, possible gaps 0"))
        assertEquals("Mode: EEG | 250 Hz, 70 channels  (recording R01) | NORMAL",
            s("mode Impedance -> Eeg (handle=5 mode=Eeg rate=250.0Hz channels=70 bufferSize=1250 dataReadyPercent=1) [recording R01]"))
        assertEquals("Mode: Idle |  | NORMAL", s("mode Eeg -> Idle (handle=5 mode=Idle rate=250.0Hz channels=70 bufferSize=1250 dataReadyPercent=1)"))
        assertEquals("Desktop connected | 192.168.50.243 | GOOD", s("/192.168.50.243:49154 -> Controller_CreateDevice"))
        assertNull(s("/192.168.50.243:49154 <- Amplifier_GetPower OK 6 ms"))
        assertNull(s("data: 207 answers (20.7/s), 1376 KB in the last 10 s; errors so far 0; desktop queue 6 KB"))
        assertNull(s("/192.168.50.243:49154 <- DeviceManager_DeviceAttach ERROR UNAVAILABLE \"Channel shutdownNow invoked\" after 351255 ms"))
    }

    /** Preview: ./gradlew testDebugUnitTest -Dpreview.log=<events.log> prints the screen version of a real log. */
    @Test fun preview() {
        val path = System.getProperty("preview.log") ?: return
        println("PREVIEW-START")
        File(path).readLines().forEach { line ->
            val msg = line.substringAfter(' ')
            ScreenLog.summarize(msg)?.let { println(line.substring(11, 19) + "  " + it.title.padEnd(18) + it.detail.replace("\n", "\n" + " ".repeat(28))) }
        }
        println("PREVIEW-END")
    }
}
