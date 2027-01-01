package com.marvis.bandremote.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.marvis.bandremote.App

class WakeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        runCatching { App.instance.ensureTransportStarted() }
    }
}
