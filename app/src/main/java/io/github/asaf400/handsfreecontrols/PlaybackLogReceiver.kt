package io.github.asaf400.handsfreecontrols

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Shows playback progress from the Bluetooth process in Bespoke's event log. */
class PlaybackLogReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val message = intent.getStringExtra(EXTRA_MESSAGE)?.take(300) ?: return
        EventLog.append(context, message)
    }

    companion object {
        const val EXTRA_MESSAGE = "message"
    }
}
