package com.safeshare.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.Priority
import com.google.android.gms.location.LocationServices
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SharingService : Service() {
    companion object {
        const val ACTION_START = "com.safeshare.app.START"
        const val ACTION_STOP = "com.safeshare.app.STOP"
        private const val CHANNEL_ID = "safe_share_active"
        private const val NOTIFICATION_ID = 1001
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var prefs: android.content.SharedPreferences
    private val fusedLocationClient by lazy { LocationServices.getFusedLocationProviderClient(this) }
    private var statusTicker: android.os.Handler? = null

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent == null) return
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val percent = if (level >= 0 && scale > 0) level * 100 / scale else null
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            uploadStatus(percent, charging)
        }
    }

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            val location = result.lastLocation ?: return
            scope.launch {
                postJson(
                    "/api/v1/location",
                    JSONObject()
                        .put("latitude", location.latitude)
                        .put("longitude", location.longitude)
                        .put("accuracy", location.accuracy)
                        .put("timestamp", SimpleDateFormat(
                            "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
                            Locale.US
                        ).format(Date()))
                        .toString()
                )
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences("safe_share", Context.MODE_PRIVATE)
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        prefs.edit().putBoolean("sharing_enabled", true).apply()
        startForeground(NOTIFICATION_ID, buildNotification())
        startLocationUpdates()
        registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))

        uploadStatus()
        uploadCallLogs()
        startPeriodicStatus()
        return START_STICKY
    }

    private fun startPeriodicStatus() {
        statusTicker = android.os.Handler(android.os.Looper.getMainLooper())
        val runnable = object : Runnable {
            override fun run() {
                uploadStatus()
                uploadCallLogs()
                statusTicker?.postDelayed(this, 15 * 60 * 1000)
            }
        }
        statusTicker?.postDelayed(runnable, 15 * 60 * 1000)
    }

    private fun startLocationUpdates() {
        val request = LocationRequest.Builder(Priority.PRIORITY_BALANCED_POWER_ACCURACY, 60_000)
            .setMinUpdateDistanceMeters(50f)
            .setMaxUpdateDelayMillis(5 * 60_000)
            .build()
        try {
            fusedLocationClient.requestLocationUpdates(request, locationCallback, mainLooper)
        } catch (_: SecurityException) {
            // Location permission was not granted.
        }
    }

    private fun uploadStatus(percent: Int? = null, charging: Boolean? = null) {
        scope.launch {
            val battery = if (percent != null) {
                percent
            } else {
                val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
                val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
                if (level >= 0 && scale > 0) level * 100 / scale else null
            }
            val isCharging = charging ?: run {
                val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
                status == BatteryManager.BATTERY_STATUS_CHARGING ||
                    status == BatteryManager.BATTERY_STATUS_FULL
            }
            postJson(
                "/api/v1/status",
                JSONObject()
                    .put("battery", battery)
                    .put("charging", isCharging)
                    .put("network", networkName())
                    .put("timestamp", utcNow())
                    .toString()
            )
        }
    }

    private fun uploadCallLogs() {
        scope.launch {
            try {
                val items = JSONArray()
                val cursor = contentResolver.query(
                    android.provider.CallLog.Calls.CONTENT_URI,
                    arrayOf(
                        android.provider.CallLog.Calls.NUMBER,
                        android.provider.CallLog.Calls.TYPE,
                        android.provider.CallLog.Calls.DURATION,
                        android.provider.CallLog.Calls.DATE
                    ),
                    null,
                    null,
                    "${android.provider.CallLog.Calls.DATE} DESC"
                )
                cursor?.use {
                    var count = 0
                    while (it.moveToNext() && count < 100) {
                        val typeCode = it.getInt(it.getColumnIndexOrThrow(android.provider.CallLog.Calls.TYPE))
                        val type = when (typeCode) {
                            android.provider.CallLog.Calls.OUTGOING_TYPE -> "outgoing"
                            android.provider.CallLog.Calls.MISSED_TYPE -> "missed"
                            android.provider.CallLog.Calls.REJECTED_TYPE -> "rejected"
                            else -> "incoming"
                        }
                        items.put(
                            JSONObject()
                                .put("number", it.getString(it.getColumnIndexOrThrow(android.provider.CallLog.Calls.NUMBER)))
                                .put("type", type)
                                .put("duration", it.getLong(it.getColumnIndexOrThrow(android.provider.CallLog.Calls.DURATION)))
                                .put("timestamp", it.getLong(it.getColumnIndexOrThrow(android.provider.CallLog.Calls.DATE)))
                        )
                        count++
                    }
                }
                postJson("/api/v1/calls", JSONObject().put("items", items).toString())
            } catch (_: SecurityException) {
                // Call log permission was not granted.
            }
        }
    }

    private fun networkName(): String {
        val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = manager.activeNetwork ?: return "offline"
        val capabilities = manager.getNetworkCapabilities(network) ?: return "offline"
        return when {
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "other"
        }
    }

    private fun postJson(path: String, body: String) {
        val serverUrl = prefs.getString("server_url", null) ?: return
        val apiKey = prefs.getString("api_key", null) ?: return
        try {
            ApiClient.http.newCall(
                ApiClient.jsonRequest("$serverUrl$path", apiKey, body)
            ).execute().use { }
        } catch (_: Exception) {
        }
    }

    private fun utcNow(): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US).format(Date())

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Safe Share active",
            NotificationManager.IMPORTANCE_LOW
        )
        channel.description = "Shown while Safe Share is transmitting consented data"
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val stopIntent = Intent(this, SharingService::class.java).setAction(ACTION_STOP)
        val stopPending = PendingIntent.getService(
            this,
            0,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val openIntent = Intent(this, MainActivity::class.java)
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("Safe Share is active")
            .setContentText("Location and status sharing are enabled")
            .setContentIntent(openPending)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop sharing", stopPending)
            .build()
    }

    override fun onDestroy() {
        prefs.edit().putBoolean("sharing_enabled", false).apply()
        try {
            fusedLocationClient.removeLocationUpdates(locationCallback)
            unregisterReceiver(batteryReceiver)
        } catch (_: Exception) {
        }
        statusTicker?.removeCallbacksAndMessages(null)
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
