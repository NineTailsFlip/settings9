package io.github.ninetailsflip.settings

import android.media.AudioManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VolumeTest {

    @Test
    fun `the panel shows the one volume and the ringer mode`() {
        assertEquals("Volume · 9 of 15", VolumeText.title(9, 15, Ringer.NORMAL, muted = false))
        assertEquals("Volume · 9 of 15 · vibrate", VolumeText.title(9, 15, Ringer.VIBRATE, muted = false))
        assertEquals("Volume · off · silent", VolumeText.title(0, 15, Ringer.SILENT, muted = false))
        assertEquals("Volume · off", VolumeText.title(9, 15, Ringer.NORMAL, muted = true))
    }

    @Test
    fun `followers take the same fraction of their range and never go silent`() {
        // Media 15 steps; ring 0..7; calls 1..15.
        assertEquals(7, GlobalVolume.follower(15, 15, 0, 7))
        assertEquals(5, GlobalVolume.follower(11, 15, 0, 7))
        assertEquals(11, GlobalVolume.follower(11, 15, 1, 15))
        assertEquals(1, GlobalVolume.follower(0, 15, 0, 7))
        assertEquals(1, GlobalVolume.follower(1, 15, 0, 7))
        assertEquals(1, GlobalVolume.follower(0, 15, 1, 15))
    }

    @Test
    fun `a follower moved elsewhere moves media, and that leads back to it`() {
        for (ring in 1..7) {
            val media = GlobalVolume.master(ring, 7, 15)
            assertEquals(ring, GlobalVolume.follower(media, 15, 0, 7))
        }
        for (call in 1..15) {
            assertEquals(call, GlobalVolume.follower(GlobalVolume.master(call, 15, 15), 15, 1, 15))
        }
        assertEquals(setOf(AudioManager.STREAM_RING, AudioManager.STREAM_NOTIFICATION),
            GlobalVolume.FOLLOWERS.filter { GlobalVolume.ringerBound(it) }.toSet())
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

    @Test
    fun `a toast goes by itself a little after its time if the hide never comes`() {
        assertEquals(3_500L, ToastTiming.safetyMs(0))
        assertEquals(5_000L, ToastTiming.safetyMs(1))
    }
}
