package com.keren.tracker

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private lateinit var urlField: EditText
    private lateinit var tokenField: EditText
    private lateinit var keywordField: EditText
    private lateinit var pinField: EditText
    private lateinit var statusView: TextView
    private lateinit var permView: TextView
    private lateinit var sharingView: TextView

    companion object {
        const val PREFS = "tracker_prefs"
        const val KEY_BASE_URL = "base_url"
        const val KEY_TOKEN = "report_token"
        const val KEY_SHARING = "sharing_on"
        const val KEY_LAST_STATUS = "last_status"
        const val KEY_LAST_SENT_TS = "last_sent_ts"
        const val KEY_SMS_KEYWORD = "sms_keyword"
        const val KEY_SMS_PIN = "sms_pin"
        const val KEY_EMERGENCY = "emergency_on"
        const val KEY_EMERGENCY_SENDER = "emergency_sender"
        const val KEY_LAST_SMS_TS = "last_sms_ts"
        const val DEFAULT_BASE_URL = "https://YOUR_SERVER_URL/tracker"
        private const val REQ_FINE = 1001
        private const val REQ_BACKGROUND = 1002
        private const val REQ_NOTIFICATIONS = 1003
        private const val REQ_SMS = 1004

        // KEREN style
        private val BG = Color.parseColor("#0B1220")
        private val CARD = Color.parseColor("#16213A")
        private val CARD_EDGE = Color.parseColor("#24365E")
        private val ACCENT = Color.parseColor("#22D3EE")
        private val TEXT = Color.parseColor("#E2E8F0")
        private val MUTED = Color.parseColor("#94A3B8")
        private val DANGER = Color.parseColor("#F87171")
        private val OK_GREEN = Color.parseColor("#34D399")
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(14), dp(16), dp(14))
        background = GradientDrawable().apply {
            cornerRadius = dp(16).toFloat()
            setColor(CARD)
            setStroke(dp(1), CARD_EDGE)
        }
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(0, dp(8), 0, dp(8)) }
    }

    private fun sectionTitle(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 13f
        setTextColor(ACCENT)
        typeface = Typeface.DEFAULT_BOLD
        letterSpacing = 0.08f
        setPadding(0, 0, 0, dp(8))
    }

    private fun label(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 13f
        setTextColor(MUTED)
        setPadding(0, dp(10), 0, dp(4))
    }

    private fun field(hintText: String, value: String, input: Int): EditText =
        EditText(this).apply {
            setText(value)
            hint = hintText
            inputType = input
            isSingleLine = true
            textSize = 15f
            setTextColor(TEXT)
            setHintTextColor(MUTED)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor("#0E1830"))
                setStroke(dp(1), CARD_EDGE)
            }
        }

    private fun accentButton(text: String, onClick: () -> Unit): Button =
        Button(this).apply {
            this.text = text
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#06202B"))
            setPadding(0, dp(14), 0, dp(14))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(ACCENT)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(6), 0, dp(6)) }
            setOnClickListener { onClick() }
        }

    private fun plainButton(text: String, onClick: () -> Unit): Button =
        Button(this).apply {
            this.text = text
            textSize = 15f
            setTextColor(TEXT)
            setPadding(0, dp(11), 0, dp(11))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#1E2C4D"))
                setStroke(dp(1), CARD_EDGE)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(5), 0, dp(5)) }
            setOnClickListener { onClick() }
        }


    private fun helper(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 12f
        setTextColor(MUTED)
        setPadding(dp(2), dp(4), dp(2), dp(2))
    }

    private fun showTips() {
        val message = """
            HOW TO SET UP

            1. Server URL
            Enter the address of your own tracker server, for example:
            https://example.com/tracker
            Replace YOUR_SERVER_URL with your real server address.

            2. Report token
            On your server, open the tokens file and copy the value after REPORT_TOKEN=.
            Paste it here. Never share this token publicly.

            3. SMS trigger keyword and PIN (optional)
            Choose a keyword and a 4-6 digit PIN.
            Family can then text you: KEYWORD PIN
            Example: TRACKME 1234
            The phone replies with its location and switches to fast emergency updates.
            Text STOP to end emergency mode.

            4. Permissions
            Tap Grant permissions and allow Location, then "Allow all the time",
            Notifications, and SMS if you use the SMS trigger.

            5. Start sharing
            Tap Save settings, then Start sharing.
            The status card shows when the last update was sent.

            6. Set current place as Home
            Stand at home and tap this once. The server will then label
            this place as Home on the map page.

            7. Battery
            In Android app settings, set Battery to Unrestricted so
            sharing is not stopped in the background.

            Your location goes only to your own server. There is no
            third-party tracking service in between.
        """.trimIndent()
        AlertDialog.Builder(this)
            .setTitle("Tips")
            .setMessage(message)
            .setPositiveButton("Got it", null)
            .show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(22), dp(18), dp(22))
            setBackgroundColor(BG)
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        val tipsButton = Button(this).apply {
            text = "?"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(TEXT)
            contentDescription = "Tips: what to enter in each field"
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#1E2C4D"))
                setStroke(dp(1), CARD_EDGE)
            }
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            setOnClickListener { showTips() }
        }
        topRow.addView(tipsButton)
        root.addView(topRow)

        val logo = ImageView(this).apply {
            setImageResource(R.drawable.logo)
            contentDescription = "KEREN Tracker logo"
            layoutParams = LinearLayout.LayoutParams(dp(96), dp(96)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
        }
        root.addView(logo)

        val title = TextView(this).apply {
            text = "KEREN Tracker"
            textSize = 27f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(TEXT)
            gravity = Gravity.CENTER
        }
        root.addView(title)

        val subtitle = TextView(this).apply {
            text = "Your location, on your own server.\nPaste your report token once, then tap Start sharing."
            textSize = 14f
            setTextColor(MUTED)
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, dp(10))
        }
        root.addView(subtitle)

        // Status card
        val statusCard = card()
        statusCard.addView(sectionTitle("STATUS"))
        sharingView = TextView(this).apply {
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(TEXT)
        }
        statusCard.addView(sharingView)
        statusView = TextView(this).apply {
            textSize = 14f
            setTextColor(MUTED)
            setPadding(0, dp(6), 0, 0)
        }
        statusCard.addView(statusView)
        root.addView(statusCard)

        // Main actions
        root.addView(accentButton("Start sharing") { startSharing() })
        root.addView(plainButton("Stop sharing") { stopSharing() })
        root.addView(plainButton("Set current place as Home") { setHome() })

        // Permissions card
        val permCard = card()
        permCard.addView(sectionTitle("PERMISSIONS"))
        permView = TextView(this).apply {
            textSize = 14f
            setTextColor(TEXT)
        }
        permCard.addView(permView)
        permCard.addView(plainButton("Grant permissions") { requestPermissionsFlow() })
        permCard.addView(plainButton("Open app settings") {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", packageName, null)
                )
            )
        })
        root.addView(permCard)

        // Settings card
        val settingsCard = card()
        settingsCard.addView(sectionTitle("SETTINGS"))
        settingsCard.addView(label("Server URL"))
        urlField = field(
            "Server URL",
            prefs.getString(KEY_BASE_URL, DEFAULT_BASE_URL) ?: DEFAULT_BASE_URL,
            InputType.TYPE_TEXT_VARIATION_URI
        )
        settingsCard.addView(urlField)
        settingsCard.addView(helper("Address of your own tracker server, for example https://example.com/tracker"))

        settingsCard.addView(label("Report token"))
        tokenField = field(
            "Paste your REPORT_TOKEN here",
            prefs.getString(KEY_TOKEN, "") ?: "",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        )
        settingsCard.addView(tokenField)
        settingsCard.addView(helper("The REPORT_TOKEN value from your server tokens file. Keep it secret."))

        settingsCard.addView(label("SMS trigger keyword (family sends this by SMS)"))
        keywordField = field(
            "Example: TRACKME",
            prefs.getString(KEY_SMS_KEYWORD, "") ?: "",
            InputType.TYPE_CLASS_TEXT
        )
        settingsCard.addView(keywordField)
        settingsCard.addView(helper("Optional. Family can text this keyword with the PIN to request your location."))

        settingsCard.addView(label("SMS PIN (sent together with the keyword)"))
        pinField = field(
            "4-6 digit PIN",
            prefs.getString(KEY_SMS_PIN, "") ?: "",
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        )
        settingsCard.addView(pinField)
        settingsCard.addView(helper("Optional. Example SMS: TRACKME 1234"))

        settingsCard.addView(accentButton("Save settings") { saveSettings() })
        root.addView(settingsCard)

        val note = TextView(this).apply {
            text = "Battery friendly: while moving, an update is sent every 75 metres; while stationary, every 10 minutes. " +
                "An emergency SMS switches to fast updates. In app settings, set Battery to Unrestricted."
            textSize = 12.5f
            setTextColor(MUTED)
            setPadding(dp(4), dp(10), dp(4), 0)
        }
        root.addView(note)

        val scroll = ScrollView(this).apply { setBackgroundColor(BG) }
        scroll.addView(root)
        setContentView(scroll)

        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        // Android 14+ may refuse a location FGS start from BOOT_COMPLETED;
        // resume sharing here if it was left ON.
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_SHARING, false) &&
            (prefs.getString(KEY_TOKEN, "") ?: "").isNotEmpty() && hasFineLocation()
        ) {
            ContextCompat.startForegroundService(this, Intent(this, LocationService::class.java))
        }
        refreshStatus()
    }

    private fun saveSettings() {
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(KEY_BASE_URL, urlField.text.toString().trim().trimEnd('/'))
            .putString(KEY_TOKEN, tokenField.text.toString().trim())
            .putString(KEY_SMS_KEYWORD, keywordField.text.toString().trim())
            .putString(KEY_SMS_PIN, pinField.text.toString().trim())
            .apply()
        refreshStatus("Saved.")
    }

    private fun setHome() {
        saveSettings()
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val token = prefs.getString(KEY_TOKEN, "") ?: ""
        if (token.isEmpty()) {
            refreshStatus("Paste your report token and tap Save settings first.")
            return
        }
        if (!hasFineLocation()) {
            refreshStatus("Grant the location permission first.")
            requestPermissionsFlow()
            return
        }
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val loc = try {
            lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                ?: lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
        } catch (_: Exception) {
            null
        }
        if (loc == null) {
            refreshStatus("No location fix yet. Start sharing, wait a moment, then try again.")
            return
        }
        val base = (prefs.getString(KEY_BASE_URL, DEFAULT_BASE_URL)
            ?: DEFAULT_BASE_URL).trimEnd('/')
        refreshStatus("Setting Home...")
        Executors.newSingleThreadExecutor().execute {
            var msg: String
            try {
                val url = URL(base + "/api/zone/home?t=" + URLEncoder.encode(token, "UTF-8"))
                val conn = url.openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.connectTimeout = 15_000
                conn.readTimeout = 15_000
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                val body = JSONObject()
                    .put("lat", loc.latitude)
                    .put("lon", loc.longitude)
                    .toString()
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                conn.disconnect()
                msg = if (code in 200..299) {
                    "Home is set. This place will now be recognised as Home."
                } else {
                    "Could not set Home (server error $code)."
                }
            } catch (e: Exception) {
                msg = "Could not set Home. Check your internet connection and server URL."
            }
            runOnUiThread { refreshStatus(msg) }
        }
    }

    private fun hasFineLocation(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    private fun hasBackgroundLocation(): Boolean =
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) true
        else ContextCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_BACKGROUND_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

    private fun hasNotifications(): Boolean =
        if (Build.VERSION.SDK_INT < 33) true
        else ContextCompat.checkSelfPermission(
            this, Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED

    private fun hasSms(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECEIVE_SMS) ==
            PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.SEND_SMS) ==
            PackageManager.PERMISSION_GRANTED

    private fun requestPermissionsFlow() {
        when {
            !hasFineLocation() -> ActivityCompat.requestPermissions(
                this,
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                ),
                REQ_FINE
            )
            !hasBackgroundLocation() -> {
                // Android 11+: background location must be requested separately,
                // after foreground location is granted. User picks "Allow all the time".
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION),
                    REQ_BACKGROUND
                )
            }
            !hasNotifications() -> ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                REQ_NOTIFICATIONS
            )
            !hasSms() -> ActivityCompat.requestPermissions(
                this,
                arrayOf(
                    Manifest.permission.RECEIVE_SMS,
                    Manifest.permission.SEND_SMS
                ),
                REQ_SMS
            )
            else -> refreshStatus("All permissions are granted.")
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        // Continue the chain only after the foreground-location step;
        // re-requesting a denied background permission would loop the dialog.
        if (requestCode == REQ_FINE && hasFineLocation()) {
            requestPermissionsFlow()
        }
        refreshStatus()
    }

    private fun startSharing() {
        saveSettings()
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val token = prefs.getString(KEY_TOKEN, "") ?: ""
        if (token.isEmpty()) {
            refreshStatus("Paste your report token and tap Save settings first.")
            return
        }
        val serverUrl = prefs.getString(KEY_BASE_URL, "") ?: ""
        if (serverUrl.isEmpty() || serverUrl.contains("YOUR_SERVER_URL")) {
            refreshStatus("Enter your real server URL in Settings first. Tap ? for tips.")
            return
        }
        if (!hasFineLocation()) {
            refreshStatus("Grant the location permission first.")
            requestPermissionsFlow()
            return
        }
        prefs.edit().putBoolean(KEY_SHARING, true).apply()
        val intent = Intent(this, LocationService::class.java)
        ContextCompat.startForegroundService(this, intent)
        refreshStatus("Sharing is ON. The notification shows the last sent time.")
    }

    private fun stopSharing() {
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit()
            .putBoolean(KEY_SHARING, false)
            .putBoolean(KEY_EMERGENCY, false)
            .apply()
        stopService(Intent(this, LocationService::class.java))
        refreshStatus("Sharing OFF.")
    }

    private fun refreshStatus(extra: String? = null) {
        if (!::statusView.isInitialized) return
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val sharing = prefs.getBoolean(KEY_SHARING, false)
        val emergency = prefs.getBoolean(KEY_EMERGENCY, false)
        val lastTs = prefs.getLong(KEY_LAST_SENT_TS, 0L)
        val lastStatus = prefs.getString(KEY_LAST_STATUS, "") ?: ""
        val fmt = SimpleDateFormat("dd MMM, hh:mm:ss a", Locale.ENGLISH)
        val lastText = if (lastTs > 0) fmt.format(Date(lastTs * 1000)) else "not sent yet"

        if (::sharingView.isInitialized) {
            sharingView.text = when {
                emergency -> "EMERGENCY ON"
                sharing -> "Sharing ON"
                else -> "Sharing OFF"
            }
            sharingView.setTextColor(
                when {
                    emergency -> DANGER
                    sharing -> OK_GREEN
                    else -> MUTED
                }
            )
        }

        permView.text = buildString {
            append("Location: ").append(if (hasFineLocation()) "Granted" else "Not granted")
            append("\nBackground location (Allow all the time): ")
            append(if (hasBackgroundLocation()) "Granted" else "Not granted - needed before Start")
            append("\nNotifications: ").append(if (hasNotifications()) "Granted" else "Not granted")
            append("\nSMS (trigger + reply): ").append(if (hasSms()) "Granted" else "Not granted")
        }

        statusView.text = buildString {
            append("Last sent: ").append(lastText)
            if (lastStatus.isNotEmpty()) append("\nLast result: ").append(lastStatus)
            if (!extra.isNullOrEmpty()) append("\n").append(extra)
        }
    }
}
