package com.keren.tracker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val prefs = context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(MainActivity.KEY_SHARING, false)) return
        val token = prefs.getString(MainActivity.KEY_TOKEN, "") ?: ""
        if (token.isEmpty()) return
        try {
            ContextCompat.startForegroundService(
                context, Intent(context, LocationService::class.java)
            )
        } catch (_: Exception) {
            // Android 14+ can refuse a location FGS start from BOOT_COMPLETED.
            // MainActivity.onResume resumes sharing when the app is next opened.
        }
    }
}
