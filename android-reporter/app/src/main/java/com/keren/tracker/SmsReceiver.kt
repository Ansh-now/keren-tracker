package com.keren.tracker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioManager
import android.media.RingtoneManager
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Telephony
import android.telephony.SmsManager
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * SMS emergency trigger. Family sends an SMS containing the keyword + PIN
 * (set in the app). On match the phone:
 *  - switches from silent/vibrate to full ring and plays the alarm tone,
 *  - starts location sharing in emergency mode,
 *  - replies by SMS with coordinates + Maps link (works without internet).
 * A STOP keyword SMS turns emergency mode off.
 */
class SmsReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val prefs = context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
        val keyword = (prefs.getString(MainActivity.KEY_SMS_KEYWORD, "") ?: "").trim()
        val pin = (prefs.getString(MainActivity.KEY_SMS_PIN, "") ?: "").trim()
        if (keyword.isEmpty() || pin.isEmpty()) return

        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        for (msg in messages) {
            val sender = msg.originatingAddress ?: continue
            val body = (msg.messageBody ?: "").trim()
            val upper = body.uppercase(Locale.ROOT)
            val trigger = (keyword + pin).uppercase(Locale.ROOT).replace(" ", "")
            val compact = upper.replace(" ", "")
            if (!compact.contains(trigger)) continue

            if (compact.contains("STOP")) {
                prefs.edit()
                    .putBoolean(MainActivity.KEY_EMERGENCY, false)
                    .putString(MainActivity.KEY_LAST_STATUS, "Emergency stopped by SMS")
                    .apply()
                sendSms(sender, "KEREN TRACKER: emergency tracking has been stopped.")
                continue
            }

            // Ring loudly even from silent/vibrate.
            try {
                val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                audio.ringerMode = AudioManager.RINGER_MODE_NORMAL
                val max = audio.getStreamMaxVolume(AudioManager.STREAM_RING)
                audio.setStreamVolume(AudioManager.STREAM_RING, max, 0)
                val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                    ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                val ringtone = RingtoneManager.getRingtone(context, uri)
                ringtone?.play()
                Handler(Looper.getMainLooper()).postDelayed({ ringtone?.stop() }, 20_000)
            } catch (_: Exception) {
            }

            prefs.edit()
                .putBoolean(MainActivity.KEY_EMERGENCY, true)
                .putBoolean(MainActivity.KEY_SHARING, true)
                .putString(MainActivity.KEY_EMERGENCY_SENDER, sender)
                .putString(MainActivity.KEY_LAST_STATUS, "SMS trigger mila: $sender")
                .apply()

            // SMS reception is an FGS-start exemption on Android 12+.
            try {
                ContextCompat.startForegroundService(
                    context, Intent(context, LocationService::class.java)
                )
            } catch (_: Exception) {
            }

            val pending = goAsync()
            Executors.newSingleThreadExecutor().execute {
                try {
                    val loc = fetchLocation(context)
                    sendSms(sender, composeReply(context, loc))
                    prefs.edit()
                        .putLong(
                            MainActivity.KEY_LAST_SMS_TS,
                            System.currentTimeMillis() / 1000
                        )
                        .apply()
                } finally {
                    pending.finish()
                }
            }
        }
    }

    private fun fetchLocation(context: Context): Location? {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        var best: Location? = null
        try {
            for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
                val l = lm.getLastKnownLocation(p)
                if (l != null && (best == null || l.time > best!!.time)) best = l
            }
        } catch (_: Exception) {
        }
        val freshEnough = best != null &&
            System.currentTimeMillis() - best!!.time < 120_000
        if (freshEnough) return best

        // Ask for one fresh fix, wait up to 45 seconds.
        val latch = CountDownLatch(1)
        var fresh: Location? = null
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                fresh = location
                latch.countDown()
            }
            @Deprecated("Deprecated in API 29")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}
        }
        try {
            val looper = Looper.getMainLooper()
            for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
                try {
                    lm.requestSingleUpdate(p, listener, looper)
                } catch (_: Exception) {
                }
            }
            latch.await(45, TimeUnit.SECONDS)
        } catch (_: Exception) {
        } finally {
            try {
                lm.removeUpdates(listener)
            } catch (_: Exception) {
            }
        }
        return fresh ?: best
    }

    private fun composeReply(context: Context, loc: Location?): String {
        val battIntent = context.registerReceiver(
            null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        )
        val level = battIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val batt = if (level >= 0 && scale > 0) (level * 100 / scale) else -1
        val time = SimpleDateFormat("dd MMM hh:mm a", Locale.ENGLISH).format(Date())
        if (loc == null) {
            return "KEREN TRACKER: location not available yet (GPS may be off). " +
                "Battery $batt%. Time $time. The phone has been set to ring."
        }
        val lat = String.format(Locale.US, "%.6f", loc.latitude)
        val lon = String.format(Locale.US, "%.6f", loc.longitude)
        val acc = if (loc.hasAccuracy()) loc.accuracy.toInt() else -1
        return "KEREN TRACKER LOCATION: $lat,$lon " +
            "https://www.google.com/maps?q=$lat,$lon " +
            "Accuracy ${acc}m, Battery $batt%, $time. " +
            "Updates will follow every 10 minutes. Reply STOP to end emergency tracking."
    }

    companion object {
        fun sendSms(number: String, text: String) {
            try {
                val sms = SmsManager.getDefault()
                val parts = sms.divideMessage(text)
                sms.sendMultipartTextMessage(number, null, parts, null, null)
            } catch (_: Exception) {
            }
        }
    }
}
