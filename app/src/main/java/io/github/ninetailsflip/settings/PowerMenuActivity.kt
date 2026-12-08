package io.github.ninetailsflip.settings

import android.content.Intent
import android.os.Bundle

/**
 * The power menu ([PowerScreen]) as a panel of its own, also over the lock screen: started by
 * the system (patch 0016) when the red key is held. Gone once anything else comes to the front.
 */
class PowerMenuActivity : ScreenActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        super.onCreate(savedInstanceState)
    }

    override fun pageFor(intent: Intent): Pair<String, String?> = Screens.POWER to null

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) finish()
    }

    /** Nothing opens from here but the emergency dialer, which is its own app. */
    override fun open(name: String, arg: String?) {
        startActivity(intentFor(this, name, arg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        finish()
    }
}
