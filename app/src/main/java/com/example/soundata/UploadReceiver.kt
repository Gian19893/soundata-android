package com.soundata.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class UploadReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        if (intent?.action == "com.example.datasound.WIDGET_UPLOAD") {
            val id = intent.getStringExtra("id") ?: return

            // Usa CoroutineScope per lanciare la coroutine
            CoroutineScope(Dispatchers.IO).launch {
                val data = fetchDataFromServer(id)
                showDataNotification(context, data)
            }
        }
    }

    private suspend fun fetchDataFromServer(id: String): String {
        delay(1000) // simulazione chiamata di rete
        return "Dati recuperati per ID: $id"
    }

    private fun showDataNotification(context: Context?, data: String) {
        if (context == null) return

        val channelId = "DATA_NOTIFICATION_CHANNEL"
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "Data Notifications",
                NotificationManager.IMPORTANCE_HIGH
            )
            manager.createNotificationChannel(channel)
        }

        val notification = NotificationCompat.Builder(context, channelId)
            .setContentTitle("Dati Ricevuti")
            .setContentText(data)
            .setSmallIcon(R.drawable.ic_play)  // Assicurati di avere questa risorsa nel progetto
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .build()

        manager.notify(202, notification)
    }
}
