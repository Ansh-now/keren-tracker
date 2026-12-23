package com.keren.tracker

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Battery fix v1.1 (3 Dec 2026): v1.0 held a permanent partial wake lock,
 * kept GPS+NETWORK fixes running at 120s forever, and retried uploads
 * every 30s while offline. Measured idle drain was ~5%/h with a warm
 * phone. v1.1:
 *  - No permanent wake lock (short lock only around sends; emergency
 *    mode may hold one).
 *  - MOVING mode: GPS+NETWORK 120s/100m as before.
 *  - STATIONARY mode (no >=75m movement for 10 min): GPS off, NETWORK
 *    300s only, one single GPS fix per heartbeat; significant-motion
 *    sensor wakes MOVING mode instantly.
 *  - Offline uploads: connectivity check first, exponential backoff
 *    1m -> 2m -> 5m -> 10m -> 20m -> 30m cap, reset on success.
 * Emergency SMS mode is unchanged and overrides battery saving.
 */
class LocationService : Service(), LocationListener {

    private lateinit var locationManager: LocationManager
    private var wakeLock: PowerManager.WakeLock? = null
    private val executor = Executors.newSingleThreadExecutor()

    @Volatile
    private var sending = false

    // Battery-smart state: last enqueued point + mode.
    private var lastEnqLat = 0.0
    private var lastEnqLon = 0.0
    private var lastEnqTs = 0L
    private var emergencyActive = false

    // Stationary duty-cycle state.
    private var stationary = false
    private var anchorLat = 0.0
    private var anchorLon = 0.0
    private var lastMoveTs = 0L
    private var singleFixPending = false

    // Offline upload backoff state.
    private var retryDelayMs = RETRY_BASE_MS
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val heartbeat = object : Runnable {
        override fun run() {
            heartbeatTick()
            handler.postDelayed(this, 60_000L)
        }
    }
    private val sendRetry = Runnable { trySend() }

    private var sensorManager: SensorManager? = null
    private var motionSensor: Sensor? = null
    private val motionListener = object : TriggerEventListener() {
        override fun onTrigger(event: TriggerEvent?) {
            handler.post { enterMoving("motion") }
        }
    }

    companion object {
        private const val CHANNEL_ID = "keren_tracker"
        private const val NOTIFICATION_ID = 4201
        // Moving mode: sparse fixes; movement gate decides what gets sent.
        private const val NORMAL_MIN_TIME_MS = 120_000L
        private const val NORMAL_MIN_DISTANCE_M = 100f
        // Stationary mode: cheap network fixes only; GPS sleeps.
        private const val STATIONARY_MIN_TIME_MS = 300_000L
        private const val STATIONARY_AFTER_MS = 600_000L
        // Emergency mode (SMS trigger): fast, accurate fixes.
        private const val EMERGENCY_MIN_TIME_MS = 10_000L
        private const val EMERGENCY_MIN_DISTANCE_M = 10f
        private const val MOVE_GATE_M = 75f
        private const val LOW_BATT_MOVE_GATE_M = 200f
        private const val HEARTBEAT_MS = 600_000L
        private const val LOW_BATT_HEARTBEAT_MS = 1_800_000L
        private const val RETRY_BASE_MS = 60_000L
        private const val RETRY_MAX_MS = 1_800_000L
        private const val WAKELOCK_MS = 60_000L
    }

    override fun onCreate() {
        super.onCreate()
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        motionSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION)
        createChannel()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                NOTIFICATION_ID,
                buildNotification("Starting..."),
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            )
        } else {
            startForeground(NOTIFICATION_ID, buildNotification("Starting..."))
        }
        emergencyActive = getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
            .getBoolean(MainActivity.KEY_EMERGENCY, false)
        lastMoveTs = System.currentTimeMillis()
        startLocationUpdates()
        handler.postDelayed(heartbeat, 60_000L)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // SMS trigger starts the service again; pick up emergency mode changes.
        val emergency = getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
            .getBoolean(MainActivity.KEY_EMERGENCY, false)
        if (emergency != emergencyActive) {
            emergencyActive = emergency
            if (emergencyActive) {
                stationary = false
                cancelMotionTrigger()
            }
            startLocationUpdates()
        }
        // Keep the service alive across process kills; BootReceiver restarts after reboot.
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(heartbeat)
        handler.removeCallbacks(sendRetry)
        cancelMotionTrigger()
        try {
            locationManager.removeUpdates(this)
        } catch (_: Exception) {
        }
        releaseWakeLock()
        executor.shutdownNow()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // Short wake lock around work that must finish with screen off.
    // Emergency mode may hold it continuously; normal mode never does.
    private fun acquireWakeLock(timeoutMs: Long) {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (wakeLock == null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "KerenTracker:work")
                wakeLock?.setReferenceCounted(false)
            }
            if (wakeLock?.isHeld != true) wakeLock?.acquire(timeoutMs)
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
    }

    private fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    private fun startLocationUpdates() {
        if (!hasLocationPermission()) {
            updateStatus("Location permission is not granted")
            return
        }
        try {
            locationManager.removeUpdates(this)
        } catch (_: Exception) {
        }
        try {
            when {
                emergencyActive -> {
                    acquireWakeLock(30 * 60_000L)
                    requestProvider(LocationManager.GPS_PROVIDER, EMERGENCY_MIN_TIME_MS, EMERGENCY_MIN_DISTANCE_M)
                    requestProvider(LocationManager.NETWORK_PROVIDER, EMERGENCY_MIN_TIME_MS, EMERGENCY_MIN_DISTANCE_M)
                }
                stationary -> {
                    // GPS sleeps; network fixes are cheap and enough to
                    // notice movement away from the anchor.
                    requestProvider(LocationManager.NETWORK_PROVIDER, STATIONARY_MIN_TIME_MS, 0f)
                }
                else -> {
                    requestProvider(LocationManager.GPS_PROVIDER, NORMAL_MIN_TIME_MS, NORMAL_MIN_DISTANCE_M)
                    requestProvider(LocationManager.NETWORK_PROVIDER, NORMAL_MIN_TIME_MS, NORMAL_MIN_DISTANCE_M)
                }
            }
        } catch (_: Exception) {
        }
        // Send last known immediately so the family page is never empty after Start.
        try {
            val last = locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                ?: locationManager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
            if (last != null) onLocationChanged(last)
        } catch (_: Exception) {
        }
    }

    private fun requestProvider(provider: String, minTime: Long, minDist: Float) {
        try {
            if (locationManager.isProviderEnabled(provider)) {
                locationManager.requestLocationUpdates(provider, minTime, minDist, this)
            }
        } catch (_: Exception) {
        }
    }

    private fun enterStationary() {
        if (stationary || emergencyActive) return
        stationary = true
        anchorLat = lastEnqLat
        anchorLon = lastEnqLon
        startLocationUpdates()
        armMotionTrigger()
        updateNotification("Stationary: battery saver on")
    }

    private fun enterMoving(reason: String) {
        if (!stationary) return
        stationary = false
        lastMoveTs = System.currentTimeMillis()
        cancelMotionTrigger()
        startLocationUpdates()
        // Fresh fix right away so the trail resumes without a gap.
        requestSingleGpsFix()
    }

    private fun armMotionTrigger() {
        try {
            val sensor = motionSensor ?: return
            sensorManager?.requestTriggerSensor(motionListener, sensor)
        } catch (_: Exception) {
        }
    }

    private fun cancelMotionTrigger() {
        try {
            val sensor = motionSensor ?: return
            sensorManager?.cancelTriggerSensor(motionListener, sensor)
        } catch (_: Exception) {
        }
    }

    private fun requestSingleGpsFix() {
        if (singleFixPending || !hasLocationPermission()) return
        singleFixPending = true
        acquireWakeLock(WAKELOCK_MS)
        val oneShot = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                singleFixPending = false
                try {
                    locationManager.removeUpdates(this)
                } catch (_: Exception) {
                }
                enqueuePoint(location, batteryPercent(), force = true)
                maybeEmergencySms(location, batteryPercent())
            }

            @Deprecated("Deprecated in API 29")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {
            }

            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}
        }
        try {
            locationManager.requestSingleUpdate(LocationManager.GPS_PROVIDER, oneShot, null)
            // Guard: if GPS never answers (indoors), fall back to last known.
            handler.postDelayed({
                if (singleFixPending) {
                    singleFixPending = false
                    try {
                        locationManager.removeUpdates(oneShot)
                    } catch (_: Exception) {
                    }
                    try {
                        val last = locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                            ?: locationManager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
                        if (last != null) enqueuePoint(last, batteryPercent(), force = true)
                    } catch (_: Exception) {
                    }
                }
            }, 30_000L)
        } catch (_: Exception) {
            singleFixPending = false
        }
    }

    private fun heartbeatTick() {
        val now = System.currentTimeMillis()
        // Stationary transition: no real movement for 10 minutes.
        if (!emergencyActive && !stationary && lastEnqTs > 0 &&
            now - lastMoveTs > STATIONARY_AFTER_MS
        ) {
            enterStationary()
        }
        // Stationary heartbeat: prove the phone is alive every 10 min
        // (30 min on low battery) even when it is not moving.
        val batt = batteryPercent()
        val interval = when {
            emergencyActive -> 60_000L
            batt in 0..19 -> LOW_BATT_HEARTBEAT_MS
            else -> HEARTBEAT_MS
        }
        if (now - lastEnqTs < interval) return
        if (stationary && !emergencyActive) {
            // One fresh GPS fix per heartbeat; GPS sleeps the rest.
            requestSingleGpsFix()
        } else {
            try {
                val last = locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                    ?: locationManager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
                if (last != null) enqueuePoint(last, batt, force = true)
            } catch (_: Exception) {
            }
        }
    }

    private fun enqueuePoint(location: Location, batt: Int, force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && !emergencyActive && lastEnqTs > 0) {
            val results = FloatArray(1)
            Location.distanceBetween(
                lastEnqLat, lastEnqLon, location.latitude, location.longitude, results
            )
            val gate = if (batt in 0..19) LOW_BATT_MOVE_GATE_M else MOVE_GATE_M
            val heartbeatMs = if (batt in 0..19) LOW_BATT_HEARTBEAT_MS else HEARTBEAT_MS
            if (results[0] < gate && now - lastEnqTs < heartbeatMs) return
            if (results[0] >= gate) lastMoveTs = now
        }
        val point = JSONObject().apply {
            put("lat", location.latitude)
            put("lon", location.longitude)
            put("acc", if (location.hasAccuracy()) location.accuracy.toDouble() else JSONObject.NULL)
            put("batt", if (batt >= 0) batt else JSONObject.NULL)
            put("ts", now / 1000)
        }
        lastEnqLat = location.latitude
        lastEnqLon = location.longitude
        lastEnqTs = now
        enqueue(point)
        trySend()
    }

    override fun onLocationChanged(location: Location) {
        // Pick up emergency toggles (SMS STOP does not restart the service).
        val emergency = getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
            .getBoolean(MainActivity.KEY_EMERGENCY, false)
        if (emergency != emergencyActive) {
            emergencyActive = emergency
            if (emergencyActive) {
                stationary = false
                cancelMotionTrigger()
            }
            startLocationUpdates()
            return
        }
        // In stationary mode a network fix far from the anchor means the
        // phone is moving again: wake GPS tracking immediately.
        if (stationary && !emergencyActive && lastEnqTs > 0) {
            val results = FloatArray(1)
            Location.distanceBetween(
                anchorLat, anchorLon, location.latitude, location.longitude, results
            )
            if (results[0] >= MOVE_GATE_M) {
                enterMoving("network-fix")
            }
        }
        val batt = batteryPercent()
        // Offline buffer: every accepted point is saved to disk first. If
        // internet is down, points accumulate and flush in order when it
        // returns, so the trail stays complete after an offline stretch.
        enqueuePoint(location, batt, force = false)
        maybeEmergencySms(location, batt)
    }

    private fun maybeEmergencySms(location: Location, batt: Int) {
        val prefs = getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(MainActivity.KEY_EMERGENCY, false)) return
        val sender = prefs.getString(MainActivity.KEY_EMERGENCY_SENDER, "") ?: ""
        if (sender.isEmpty()) return
        val nowSec = System.currentTimeMillis() / 1000
        val lastSms = prefs.getLong(MainActivity.KEY_LAST_SMS_TS, 0)
        if (nowSec - lastSms < 600) return
        val lat = String.format(java.util.Locale.US, "%.6f", location.latitude)
        val lon = String.format(java.util.Locale.US, "%.6f", location.longitude)
        val acc = if (location.hasAccuracy()) location.accuracy.toInt() else -1
        val time = SimpleDateFormat("dd MMM hh:mm a", Locale.ENGLISH).format(Date())
        SmsReceiver.sendSms(
            sender,
            "KEREN TRACKER LOCATION: $lat,$lon " +
                "https://www.google.com/maps?q=$lat,$lon " +
                "Accuracy ${acc}m, Battery $batt%, $time."
        )
        prefs.edit().putLong(MainActivity.KEY_LAST_SMS_TS, nowSec).apply()
    }

    private fun queueFile() = java.io.File(filesDir, "loc_queue.json")

    @Synchronized
    private fun loadQueue(): org.json.JSONArray {
        return try {
            val f = queueFile()
            if (f.exists()) org.json.JSONArray(f.readText()) else org.json.JSONArray()
        } catch (_: Exception) {
            org.json.JSONArray()
        }
    }

    @Synchronized
    private fun saveQueue(q: org.json.JSONArray) {
        try {
            queueFile().writeText(q.toString())
        } catch (_: Exception) {
        }
    }

    @Synchronized
    private fun enqueue(point: JSONObject) {
        val q = loadQueue()
        q.put(point)
        // Cap at 1000 points to bound storage.
        val trimmed = org.json.JSONArray()
        val start = maxOf(0, q.length() - 1000)
        for (i in start until q.length()) trimmed.put(q.get(i))
        saveQueue(trimmed)
    }

    @Deprecated("Deprecated in API 29")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {
    }

    override fun onProviderEnabled(provider: String) {
    }

    override fun onProviderDisabled(provider: String) {
        updateStatus("Location provider is off ($provider). Turn on phone location.")
    }

    private fun batteryPercent(): Int {
        val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        return if (level >= 0 && scale > 0) (level * 100 / scale) else -1
    }

    private fun isOnline(): Boolean {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Exception) {
            true
        }
    }

    private fun scheduleRetry() {
        handler.removeCallbacks(sendRetry)
        handler.postDelayed(sendRetry, retryDelayMs)
        retryDelayMs = minOf(retryDelayMs * 2, RETRY_MAX_MS)
    }

    private fun trySend() {
        if (sending) return
        if (loadQueue().length() == 0) return
        if (!isOnline()) {
            // No radio wake-up while offline; retry with backoff.
            updateNotification("No internet. Points are being saved (${loadQueue().length()})")
            scheduleRetry()
            return
        }
        sending = true
        acquireWakeLock(WAKELOCK_MS)
        executor.execute {
            var detail = ""
            var sentAny = false
            try {
                val prefs = getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
                val base = (prefs.getString(
                    MainActivity.KEY_BASE_URL, MainActivity.DEFAULT_BASE_URL
                ) ?: MainActivity.DEFAULT_BASE_URL).trimEnd('/')
                val token = prefs.getString(MainActivity.KEY_TOKEN, "") ?: ""
                if (token.isEmpty()) {
                    detail = "Report token is not set"
                } else {
                    // Drain the offline queue oldest-first; stop at first failure.
                    while (true) {
                        val q = loadQueue()
                        if (q.length() == 0) break
                        val point = q.getJSONObject(0)
                        val url = URL(
                            base + "/api/loc?t=" + URLEncoder.encode(token, "UTF-8")
                        )
                        val conn = url.openConnection() as HttpURLConnection
                        conn.requestMethod = "POST"
                        conn.connectTimeout = 15_000
                        conn.readTimeout = 15_000
                        conn.doOutput = true
                        conn.setRequestProperty("Content-Type", "application/json")
                        conn.outputStream.use {
                            it.write(point.toString().toByteArray(Charsets.UTF_8))
                        }
                        val code = conn.responseCode
                        val body = try {
                            (if (code in 200..299) conn.inputStream else conn.errorStream)
                                ?.bufferedReader()?.readText() ?: ""
                        } catch (_: Exception) {
                            ""
                        }
                        conn.disconnect()
                        if (code in 200..299) {
                            sentAny = true
                            val rest = org.json.JSONArray()
                            for (i in 1 until q.length()) rest.put(q.get(i))
                            saveQueue(rest)
                            detail = try {
                                val place = JSONObject(body).optString("place", "")
                                if (place.isNotEmpty()) "OK: $place" else "OK"
                            } catch (_: Exception) {
                                "OK"
                            }
                        } else {
                            detail = "Server error $code"
                            break
                        }
                    }
                }
            } catch (e: Exception) {
                detail = "No internet. Points are being saved (${loadQueue().length()})"
            }

            val queueLeft = loadQueue().length()
            if (sentAny && queueLeft == 0) {
                retryDelayMs = RETRY_BASE_MS
                val nowSec = System.currentTimeMillis() / 1000
                getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putLong(MainActivity.KEY_LAST_SENT_TS, nowSec)
                    .putString(MainActivity.KEY_LAST_STATUS, detail)
                    .apply()
                val fmt = SimpleDateFormat("hh:mm:ss a", Locale.ENGLISH)
                updateNotification("Last sent ${fmt.format(Date())}")
            } else {
                getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putString(MainActivity.KEY_LAST_STATUS, detail)
                    .apply()
                updateNotification(detail)
            }
            sending = false
            if (!emergencyActive) releaseWakeLock()
            if (queueLeft > 0) {
                handler.post { scheduleRetry() }
            }
        }
    }

    private fun updateStatus(text: String) {
        getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(MainActivity.KEY_LAST_STATUS, text)
            .apply()
        updateNotification(text)
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "KEREN Tracker", NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Live location sharing status"
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(status: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("KEREN Tracker: location sharing ON")
            .setContentText(status)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .build()
    }

    private fun updateNotification(status: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(status))
    }
}
