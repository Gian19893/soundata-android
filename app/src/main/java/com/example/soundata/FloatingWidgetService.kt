package com.soundata.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.Toast
import kotlinx.coroutines.*
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.io.File
import java.io.IOException
import kotlin.math.abs

class FloatingWidgetService : Service() {

    private var windowManager: WindowManager? = null
    private var floatingButton: View? = null
    private var isPlaying = false

    private val listeningScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val uploadScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var listeningJob: Job? = null
    private var uploadJob: Job? = null
    private lateinit var apiService: ApiService

    private fun widgetStatus(message: String) {
        android.util.Log.d("SoundataWidgetDecoder", message)
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startAsForegroundService()

        apiService = Retrofit.Builder()
            .baseUrl("https://main-7xi7.onrender.com/")
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(ApiService::class.java)

        showFloatingButton()
        startListening()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (floatingButton == null) {
            showFloatingButton()
        }
        return START_STICKY
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                "soundata_widget_channel",
                "Soundata Widget",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun startAsForegroundService() {
        val pendingIntent = PendingIntent.getActivity(
            this,
            1001,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or pendingIntentImmutableFlag()
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, "soundata_widget_channel")
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        val notification = builder
            .setContentTitle("Soundata")
            .setContentText("Widget audio attivo")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()

        startForeground(1001, notification)
    }

    private fun pendingIntentImmutableFlag(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
    }

    private fun showFloatingButton() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) return
        if (floatingButton != null) return

        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var dragging = false

        val floatingView = android.view.LayoutInflater.from(this)
            .inflate(R.layout.layout_floating_widget, null, false)

        val widgetButton = floatingView.findViewById<ImageView>(R.id.floating_button)
        widgetButton.contentDescription = "Riproduci ultimo ID Soundata"

        widgetButton.setOnClickListener {
            if (!dragging) playLastId()
        }

        widgetButton.setOnLongClickListener {
            val intent = Intent(this@FloatingWidgetService, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            startActivity(intent)
            true
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            },
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 20
            y = 250
        }

        widgetButton.setOnTouchListener { view, event ->
            val wm = windowManager ?: return@setOnTouchListener false

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    dragging = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (abs(dx) > 8 || abs(dy) > 8) dragging = true

                    val maxX = (resources.displayMetrics.widthPixels - floatingView.width).coerceAtLeast(0)
                    val maxY = (resources.displayMetrics.heightPixels - floatingView.height).coerceAtLeast(0)
                    params.x = (initialX + dx).coerceIn(0, maxX)
                    params.y = (initialY + dy).coerceIn(0, maxY)

                    wm.updateViewLayout(floatingView, params)
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (!dragging) view.performClick()
                    true
                }

                else -> true
            }
        }

        floatingButton = floatingView

        try {
            windowManager?.addView(floatingView, params)
        } catch (_: Exception) {
            floatingButton = null
        }
    }

    // Stesso decoder della MainActivity (SoundProtocol)
    private fun startListening() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            widgetStatus("Permesso microfono non concesso")
            return
        }

        listeningJob?.cancel()
        listeningJob = listeningScope.launch {
            widgetStatus("🔊 Ascolto attivo")
            try {
                SoundProtocol.listen { id -> listeningScope.launch { fetchData(id) } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                widgetStatus("❌ Errore ascolto: ${e.message}")
            }
        }
    }

    private suspend fun fetchData(id: String) {
        widgetStatus("🔊 ID rilevato: $id")
        try {
            val data = apiService.getById(id)
            widgetStatus("✅ Dati ricevuti con successo")
            showWidgetDataNotification(data)
        } catch (e: Exception) {
            widgetStatus("❌ Errore recupero dati: ${e.message}")
        }
    }

    private fun getDataContentIntent(data: DataEntryResponse): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("notification_data", data)
            action = "soundata_data_${data.id}_${System.currentTimeMillis()}"
        }

        return PendingIntent.getActivity(
            this,
            data.id.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or pendingIntentImmutableFlag()
        )
    }

    private fun showWidgetDataNotification(data: DataEntryResponse) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val message = "ID: ${data.id}\n" +
                data.text.take(120) +
                if (data.fileUrl != null) "\nContiene file" else ""

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(
                    "soundata_widget_data",
                    "Soundata dati ricevuti",
                    NotificationManager.IMPORTANCE_HIGH
                )
            )
            Notification.Builder(this, "soundata_widget_data")
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        val contentIntent = getDataContentIntent(data)

        @Suppress("DEPRECATION")
        val notification = builder
            .setContentTitle("Dati Ricevuti")
            .setContentText(message.replace("\n", " "))
            .setStyle(Notification.BigTextStyle().bigText(message))
            .setSmallIcon(android.R.drawable.ic_menu_gallery)
            .setPriority(Notification.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(contentIntent)
            .addAction(android.R.drawable.ic_menu_gallery, "Apri", contentIntent)
            .build()

        manager.notify(data.id.hashCode(), notification)
    }

    /**
     * Crea una NUOVA trasmissione con il contenuto preparato nella MainActivity
     * (last_input_text + last_file_uri). Ad ogni pressione:
     * 1) crea un nuovo ID di 5 caratteri;
     * 2) carica testo/file sul server con quell'ID;
     * 3) salva l'ID come last_id solo dopo upload riuscito;
     * 4) emette il segnale acustico di quell'ID.
     */
    private fun playLastId() {
        if (isPlaying) return

        val prefs = getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
        val text = prefs.getString("last_input_text", "") ?: ""
        val fileUriString = prefs.getString("last_file_uri", null)

        if (text.isBlank() && fileUriString.isNullOrBlank()) {
            Toast.makeText(this, "Nessun dato preparato nella Main", Toast.LENGTH_SHORT).show()
            return
        }

        val fileUri = fileUriString?.takeIf { it.isNotBlank() }?.let { Uri.parse(it) }
        val newId = SoundProtocol.newId()

        isPlaying = true
        Toast.makeText(this, "Invio dati...", Toast.LENGTH_SHORT).show()

        uploadJob = uploadScope.launch {
            try {
                uploadDataForWidget(newId, text, fileUri)
                prefs.edit().putString("last_id", newId).apply()

                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        this@FloatingWidgetService,
                        "ID $newId - trasmissione",
                        Toast.LENGTH_SHORT
                    ).show()
                }

                SoundProtocol.play(newId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.e("SoundataWidget", "INVIO FALLITO id=$newId", e)
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        this@FloatingWidgetService,
                        "Errore invio dati: ${e.message ?: "sconosciuto"}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            } finally {
                isPlaying = false
            }
        }
    }

    private suspend fun uploadDataForWidget(id: String, text: String, fileUri: Uri?) {
        val textBody = text.toRequestBody("text/plain".toMediaTypeOrNull())
        val idBody = id.toRequestBody("text/plain".toMediaTypeOrNull())

        val filePart = fileUri?.let { uri ->
            val file = copyUriToCache(uri)
            val mimeType = contentResolver.getType(uri) ?: "*/*"
            MultipartBody.Part.createFormData(
                "file",
                file.name,
                file.asRequestBody(mimeType.toMediaTypeOrNull())
            )
        }

        val response = apiService.uploadData(textBody, idBody, filePart)
        if (response.id.isBlank()) throw IOException("Il server non ha restituito un ID valido")
    }

    private fun copyUriToCache(uri: Uri): File {
        val inputStream = contentResolver.openInputStream(uri)
            ?: throw IOException("Impossibile aprire il file selezionato")

        val extension = contentResolver.getType(uri)
            ?.substringAfterLast('/', "bin")
            ?.takeIf { it.length in 1..8 }
            ?: "bin"

        val tempFile = File(cacheDir, "widget_upload_${System.currentTimeMillis()}.$extension")
        inputStream.use { input ->
            tempFile.outputStream().use { output -> input.copyTo(output) }
        }
        return tempFile
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Se l'utente chiude Soundata dalle app recenti, chiude anche il widget.
        android.util.Log.d("SoundataWidget", "App chiusa: arresto widget")
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        uploadScope.cancel()
        listeningScope.cancel()

        floatingButton?.let {
            try {
                windowManager?.removeView(it)
            } catch (_: Exception) {
            }
        }

        floatingButton = null
        windowManager = null
        isPlaying = false

        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}