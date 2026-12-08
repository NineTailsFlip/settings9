package io.github.ninetailsflip.settings

import android.media.AudioManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VolumeTest {

    @Test
    fun `the panel names the stream and its level`() {
        assertEquals("Ring · 4 of 7", VolumeText.title(AudioManager.STREAM_RING, 4, 7, Ringer.NORMAL, muted = false))
        assertEquals("Ring · vibrate", VolumeText.title(AudioManager.STREAM_RING, 0, 7, Ringer.VIBRATE, muted = false))
        assertEquals("Ring · silent", VolumeText.title(AudioManager.STREAM_RING, 0, 7, Ringer.SILENT, muted = false))
        assertEquals("Media · off", VolumeText.title(AudioManager.STREAM_MUSIC, 0, 15, Ringer.NORMAL, muted = false))
        assertEquals("Media · off", VolumeText.title(AudioManager.STREAM_MUSIC, 9, 15, Ringer.NORMAL, muted = true))
        assertEquals("Call · 3 of 5", VolumeText.title(AudioManager.STREAM_VOICE_CALL, 3, 5, Ringer.NORMAL, muted = false))
        // The ringer mode only speaks for the ring stream.
        assertEquals("Alarm · 6 of 7", VolumeText.title(AudioManager.STREAM_ALARM, 6, 7, Ringer.SILENT, muted = false))
    }

    @Test
    fun `the bar has a block a step`() {
        assertEquals("▮▮▮▮▯▯▯", VolumeText.bar(4, 7))
        assertEquals("▯▯▯", VolumeText.bar(0, 3))
        assertEquals("▮▮▮", VolumeText.bar(5, 3))
        assertEquals("", VolumeText.bar(2, 0))
    }

    @Test
    fun `a second safe-volume warning soon after the first is the answer`() {
        var now = 1_000L
        val confirm = SafeVolumeConfirm { now }
        assertFalse(confirm.warned())
        now += 1_500
        assertTrue(confirm.warned())
        // After an answer, the next warning asks again.
        now += 500
        assertFalse(confirm.warned())
        now += SafeVolumeConfirm.WINDOW_MS + 1
        assertFalse(confirm.warned())
    }

    @Test
    fun `low battery at 15 and at 5 on the way down`() {
        assertEquals(15, LowBattery.crossed(16, 15, plugged = false))
        assertEquals(15, LowBattery.crossed(20, 12, plugged = false))
        assertEquals(5, LowBattery.crossed(6, 5, plugged = false))
        // Both at once (a long sleep): the lower one.
        assertEquals(5, LowBattery.crossed(30, 4, plugged = false))
        assertNull(LowBattery.crossed(15, 14, plugged = false))
        assertNull(LowBattery.crossed(16, 15, plugged = true))
        assertNull(LowBattery.crossed(null, 10, plugged = false))
        assertNull(LowBattery.crossed(14, 16, plugged = false))
    }
}
