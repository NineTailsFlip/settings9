package io.github.ninetailsflip.settings

import android.app.KeyguardManager
import android.content.Intent
import android.media.AudioManager
import android.os.PowerManager

/**
 * The power menu, in place of SystemUI's: a long press of the red (power) key opens it
 * (android_vendor_thor2's patch 0016 starts [PowerMenuActivity] where PhoneWindowManager would
 * show SystemUI's dialog). Power off and restart ask first; airplane mode and the sound mode
 * change in place. Over the lock screen it offers only what doesn't need the phone unlocked.
 */
class PowerScreen : Screen("Power") {

    private fun locked() = context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true

    override fun subtitle(): String = if (locked()) "The phone is locked" else ""

    override fun rows(): List<Row> = buildList {
        add(Row("Power off", "turn the phone off", ok = { confirm("Power off the phone?", "Power off") { shutdown() } }))
        add(Row("Restart", "turn it off and on again", ok = { confirm("Restart the phone?", "Restart") { reboot() } }))
        val airplane = Network.airplane(context)
        add(Row("Airplane mode", onOff(airplane), marked = airplane, ok = {
            if (!Network.setAirplane(context, !airplane)) say("Android didn't change it")
            refresh()
        }))
        Sound.audio(context)?.let { audio ->
            val modes = listOf(AudioManager.RINGER_MODE_NORMAL, AudioManager.RINGER_MODE_VIBRATE, AudioManager.RINGER_MODE_SILENT)
            val step = { direction: Int ->
                val next = modes[(modes.indexOf(audio.ringerMode).coerceAtLeast(0) + direction + modes.size) % modes.size]
                runCatching { audio.ringerMode = next }.onFailure { say("Android didn't change the mode") }
                refresh()
            }
            add(Row("Sound", "${Sound.mode(context)} · ←→ or ok change", adjust = step, ok = { step(1) }))
        }
        if (locked()) {
            add(Row("Emergency call", ok = { emergency() }))
        }
    }

    override fun hint(): String = "ok choose · ‹ close"

    private fun confirm(question: String, yes: String, action: () -> Unit) =
        choose(question, listOf(yes to action, "Cancel" to {}))

    private fun power() = context.getSystemService(PowerManager::class.java)

    private fun shutdown() {
        say("powering off…")
        // PowerManager.shutdown(confirm, reason, wait) is hidden; REBOOT allows it.
        if (power()?.let { Hidden.call(it, "shutdown", Hidden.BOOLEAN to false, String::class.java to "userrequested", Hidden.BOOLEAN to false) } == null) {
            say("Android didn't power off")
        }
    }

    private fun reboot() {
        say("restarting…")
        runCatching { power()?.reboot(null) }.onFailure { say("Android didn't restart") }
    }

    // Intent.ACTION_DIAL_EMERGENCY (hidden): the phone's emergency dialer, usable while locked.
    private fun emergency() = start(Intent("android.intent.action.DIAL_EMERGENCY"))
}
