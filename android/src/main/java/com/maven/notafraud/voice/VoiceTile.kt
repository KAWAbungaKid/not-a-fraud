package com.maven.notafraud.voice

import android.app.PendingIntent
import android.content.Intent
import android.service.quicksettings.TileService

/** Quick Settings tile "Listen": the same listener as the assistant button, for when that's set to something else. */
class VoiceTile : TileService() {
    override fun onClick() {
        super.onClick()
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, ListenActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        startActivityAndCollapse(pi)
    }
}
