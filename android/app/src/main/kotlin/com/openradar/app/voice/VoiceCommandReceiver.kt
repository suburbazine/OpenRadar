package com.openradar.app.voice

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.openradar.app.OpenRadarApp

/**
 * Receives voice commands triggered via Google Assistant Routines, Tasker, or steering-wheel
 * remap tools (`com.openradar.action.VOICE_COMMAND` with string extra `command` or `query`)
 * without stealing foreground focus from OpenRadar or Android Auto.
 */
class VoiceCommandReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_VOICE_COMMAND) return
        val app = context.applicationContext as? OpenRadarApp ?: return
        val uriData = intent.dataString
        if (!uriData.isNullOrBlank() && app.engineController.executeDeepLinkUri(uriData)) {
            return
        }
        val spoken = intent.getStringExtra(EXTRA_COMMAND)
            ?: intent.getStringExtra(EXTRA_QUERY)
            ?: return
        app.engineController.executeVoiceQuery(spoken, fallbackToNavigation = false)
    }

    companion object {
        const val ACTION_VOICE_COMMAND = "com.openradar.action.VOICE_COMMAND"
        const val EXTRA_COMMAND = "command"
        const val EXTRA_QUERY = "query"
    }
}
