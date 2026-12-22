package com.safeshare.app

import android.content.Context
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SafeNotificationListener : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val prefs = getSharedPreferences("safe_share", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("sharing_enabled", false)) return
        val serverUrl = prefs.getString("server_url", null) ?: return
        val apiKey = prefs.getString("api_key", null) ?: return

        val extras = sbn.notification.extras
        val title = extras.getCharSequence("android.title")?.toString()
        val text = extras.getCharSequence("android.text")?.toString()
        val timestamp = SimpleDateFormat(
            "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
            Locale.US
        ).format(Date(sbn.postTime))
        val item = JSONObject()
            .put("package", sbn.packageName)
            .put("title", title)
            .put("text", text)
            .put("timestamp", timestamp)
        val body = JSONObject().put("items", JSONArray().put(item)).toString()

        Thread {
            try {
                ApiClient.http.newCall(
                    ApiClient.jsonRequest("$serverUrl/api/v1/notifications", apiKey, body)
                ).execute().use { }
            } catch (_: Exception) {
            }
        }.start()
    }
}
