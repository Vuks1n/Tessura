package com.tessura.mobile.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.tessura.mobile.core.TessuraCore

/** Fires at each queue's start and stop time, so a night queue runs while the phone sleeps. */
class ScheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        TessuraCore.get(context).tick()
    }
}
