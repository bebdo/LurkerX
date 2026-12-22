package com.safeshare.app

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.asRequestBody
import org.json.JSONObject
import java.io.File

class MainActivity : AppCompatActivity() {
    private lateinit var prefs: android.content.SharedPreferences
    private lateinit var statusText: TextView
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
            val locationGranted = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true
            if (locationGranted) {
                ContextCompat.startForegroundService(
                    this,
                    Intent(this, SharingService::class.java).setAction(SharingService.ACTION_START)
                )
                updateStatus("Status: sharing")
            } else {
                updateStatus("Status: stopped — location permission required")
            }
        }

    private val filePicker =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri?.let { uploadSelectedFile(it) }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = getSharedPreferences("safe_share", Context.MODE_PRIVATE)
        statusText = findViewById(R.id.statusText)

        val serverUrl = findViewById<EditText>(R.id.serverUrl)
        val pairingCode = findViewById<EditText>(R.id.pairingCode)
        serverUrl.setText(prefs.getString("server_url", ""))
        pairingCode.setText("")

        findViewById<Button>(R.id.pairButton).setOnClickListener {
            val url = serverUrl.text.toString().trim().trimEnd('/')
            val code = pairingCode.text.toString().trim()
            if (url.isBlank() || code.isBlank()) {
                Toast.makeText(this, "Server URL and pairing code are required", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            pair(url, code)
        }

        findViewById<Button>(R.id.notificationButton).setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }

        findViewById<Button>(R.id.fileButton).setOnClickListener {
            if (prefs.getString("api_key", null).isNullOrBlank()) {
                Toast.makeText(this, "Pair the phone first", Toast.LENGTH_LONG).show()
            } else {
                filePicker.launch(arrayOf("*/*"))
            }
        }

        findViewById<Button>(R.id.startButton).setOnClickListener {
            if (prefs.getString("api_key", null).isNullOrBlank()) {
                Toast.makeText(this, "Pair the phone first", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            val permissions = mutableListOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            )
            if (Build.VERSION.SDK_INT >= 33) {
                permissions.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            permissions.add(Manifest.permission.READ_CALL_LOG)
            permissionLauncher.launch(permissions.toTypedArray())
        }

        findViewById<Button>(R.id.stopButton).setOnClickListener {
            prefs.edit().putBoolean("sharing_enabled", false).apply()
            stopService(Intent(this, SharingService::class.java))
            updateStatus("Status: stopped")
        }

        updateStatus(if (isSharing()) "Status: sharing" else "Status: stopped")
    }

    private fun pair(url: String, code: String) {
        scope.launch(Dispatchers.IO) {
            try {
                val body = JSONObject()
                    .put("code", code.uppercase())
                    .put("name", Build.MANUFACTURER + " " + Build.MODEL)
                    .toString()
                val response = ApiClient.http.newCall(
                    ApiClient.jsonRequest("$url/api/v1/pair", null, body)
                ).execute()
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) throw IllegalStateException(text)
                val json = JSONObject(text)
                prefs.edit()
                    .putString("server_url", url)
                    .putString("device_id", json.getString("device_id"))
                    .putString("api_key", json.getString("api_key"))
                    .apply()
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "Paired successfully", Toast.LENGTH_LONG).show()
                    updateStatus("Status: paired")
                }
            } catch (error: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "Pairing failed: ${error.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun uploadSelectedFile(uri: Uri) {
        val serverUrl = prefs.getString("server_url", null)
        val apiKey = prefs.getString("api_key", null)
        if (serverUrl.isNullOrBlank() || apiKey.isNullOrBlank()) return

        scope.launch(Dispatchers.IO) {
            val temp = File(cacheDir, "safe-share-upload")
            try {
                contentResolver.openInputStream(uri)?.use { input ->
                    temp.outputStream().use { output -> input.copyTo(output) }
                } ?: throw IllegalStateException("Could not open file")
                if (temp.length() > 50 * 1024 * 1024) {
                    throw IllegalStateException("File exceeds 50 MB")
                }
                val name = getFileName(uri)
                val mediaType = (contentResolver.getType(uri) ?: "application/octet-stream").toMediaType()
                val requestBody = MultipartBody.Builder()
                    .setType(MultipartBody.FORM)
                    .addFormDataPart(
                        "file",
                        name,
                        temp.asRequestBody(mediaType)
                    )
                    .build()
                val request = okhttp3.Request.Builder()
                    .url("$serverUrl/api/v1/files")
                    .header("Authorization", "Bearer $apiKey")
                    .post(requestBody)
                    .build()
                val response = ApiClient.http.newCall(request).execute()
                val text = response.body?.string().orEmpty()
                withContext(Dispatchers.Main) {
                    if (response.isSuccessful) {
                        Toast.makeText(this@MainActivity, "File uploaded", Toast.LENGTH_LONG).show()
                    } else {
                        Toast.makeText(this@MainActivity, "Upload failed: $text", Toast.LENGTH_LONG).show()
                    }
                }
            } catch (error: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "Upload failed: ${error.message}", Toast.LENGTH_LONG).show()
                }
            } finally {
                temp.delete()
            }
        }
    }

    private fun getFileName(uri: Uri): String {
        val cursor = contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
        cursor?.use {
            if (it.moveToFirst()) {
                val index = it.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (index >= 0) return it.getString(index)
            }
        }
        return "selected-file"
    }

    private fun isSharing(): Boolean {
        val manager = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        for (service in manager.getRunningServices(Int.MAX_VALUE)) {
            if (service.service.className == SharingService::class.java.name) return true
        }
        return false
    }

    private fun updateStatus(text: String) {
        statusText.text = text
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
