package com.soundata.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.Body
import retrofit2.http.POST

class MyFirebaseMessagingService : FirebaseMessagingService() {

    private val serviceScope = CoroutineScope(Dispatchers.IO)
    private val notificationId = 1010
    private val channelId = "FCM_CHANNEL_ID"
    private lateinit var sharedPrefs: SharedPreferences

    override fun onCreate() {
        super.onCreate()
        sharedPrefs = getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
    }

    override fun onMessageReceived(message: RemoteMessage) {
        Log.d("FCM", "Message received: ${message.data}")

        // Verifica se il messaggio è destinato a questo dispositivo
        val lastScannedId = sharedPrefs.getString("last_scanned_id", null)
        val receivedId = message.data["id"]

        if (lastScannedId != null && receivedId == lastScannedId) {
            // Handle data payload solo se l'ID corrisponde
            val text = message.data["text"]
            val fileType = message.data["fileType"]

            if (receivedId != null) {
                val notificationText = buildString {
                    append("Nuovi dati ricevuti\n")
                    append("ID: $receivedId\n")
                    append("Testo: ${text ?: "Nessun testo"}\n")
                    append("Tipo file: ${fileType ?: "Nessun file"}")
                }

                // Mostra notifica ad alta priorità
                showHighPriorityNotification(
                    title = "Dati ricevuti per ID: $receivedId",
                    message = notificationText,
                    id = receivedId,
                    text = text,
                    fileType = fileType
                )

                // Salva i dati localmente
                saveReceivedData(receivedId, text, fileType)
            }
        }
    }

    private fun showHighPriorityNotification(
        title: String,
        message: String,
        id: String,
        text: String?,
        fileType: String?
    ) {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            putExtra("notification_id", id)
            putExtra("notification_text", text)
            putExtra("notification_fileType", fileType)
        }

        val pendingIntent = PendingIntent.getActivity(
            this,
            id.hashCode(),
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val channelId = "HIGH_PRIORITY_CHANNEL"
        val notificationBuilder = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_play)
            .setContentTitle(title)
            .setContentText(message)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setOngoing(false)

        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "Notifiche Importanti",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Canale per le notifiche urgenti"
                enableVibration(true)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            notificationManager.createNotificationChannel(channel)
        }

        notificationManager.notify(id.hashCode(), notificationBuilder.build())
    }

    private fun saveReceivedData(id: String, text: String?, fileType: String?) {
        val prefs = getSharedPreferences("received_data", Context.MODE_PRIVATE)
        prefs.edit().apply {
            putString("last_received_id", id)
            putString("last_received_text", text)
            putString("last_received_fileType", fileType)
            putLong("last_received_time", System.currentTimeMillis())
            apply()
        }
    }

    override fun onNewToken(token: String) {
        Log.d("FCM", "Refreshed token: $token")
        sendRegistrationToServer(token)
    }

    private fun sendRegistrationToServer(token: String) {
        val lastScannedId = sharedPrefs.getString("last_scanned_id", null)
        if (lastScannedId != null) {
            serviceScope.launch {
                try {
                    val logging = HttpLoggingInterceptor().apply {
                        level = HttpLoggingInterceptor.Level.BODY
                    }
                    val client = OkHttpClient.Builder()
                        .addInterceptor(logging as Interceptor)
                        .build()

                    val retrofit = Retrofit.Builder()
                        .baseUrl("https://main-7xi7.onrender.com")
                        .client(client)
                        .addConverterFactory(GsonConverterFactory.create())
                        .build()

                    val apiService = retrofit.create(FcmTokenService::class.java)
                    val response = apiService.registerToken(FcmTokenRequest(token, lastScannedId))
                    Log.d("FCM", "Token registration response: $response")
                } catch (e: Exception) {
                    Log.e("FCM", "Failed to register token", e)
                }
            }
        }
    }

    companion object {
        fun saveScannedId(context: Context, id: String) {
            val prefs = context.getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
            prefs.edit().putString("last_scanned_id", id).apply()

            // Registra immediatamente il token con l'ID scansionato
            getCurrentToken(context) { token ->
                token?.let {
                    val serviceIntent = Intent(context, MyFirebaseMessagingService::class.java)
                    serviceIntent.putExtra("token", it)
                    serviceIntent.putExtra("device_id", id)

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        context.startForegroundService(serviceIntent)
                    } else {
                        context.startService(serviceIntent)
                    }
                }
            }
        }

        fun getCurrentToken(context: Context, callback: (String?) -> Unit) {
            FirebaseMessaging.getInstance().token.addOnCompleteListener { task ->
                if (task.isSuccessful) {
                    callback(task.result)
                } else {
                    Log.e("FCM", "Failed to get token", task.exception)
                    callback(null)
                }
            }
        }
    }
}

interface FcmTokenService {
    @POST("fcm/register")
    suspend fun registerToken(@Body request: FcmTokenRequest): FcmTokenResponse
}

data class FcmTokenRequest(val token: String, val device_id: String)
data class FcmTokenResponse(val status: String, val message: String)