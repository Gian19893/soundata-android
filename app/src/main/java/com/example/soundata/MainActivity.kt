package com.soundata.app

import android.Manifest
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.*
import android.net.Uri
import android.os.*
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.example.soundata.ui.theme.DatasoundTheme
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.*
import java.io.File
import java.io.IOException
import java.util.*
import kotlin.math.*
import androidx.activity.compose.setContent
import kotlinx.coroutines.channels.Channel
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.border
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.Image
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.platform.LocalContext
import retrofit2.Call
import android.os.Parcelable
import kotlinx.parcelize.Parcelize
import java.util.Random
import android.media.RingtoneManager

data class UploadJob(
    val id: String,
    val text: String,
    val fileUri: Uri?,
    val completion: CompletableDeferred<Boolean> = CompletableDeferred()
)

@Parcelize
data class UploadResponse(val status: String, val id: String) : Parcelable

@Parcelize
data class DataEntryResponse(val id: String, val text: String, val fileUrl: String?, val fileType: String?) : Parcelable

interface ApiService {
    @Multipart
    @POST("protocol/upload")
    suspend fun uploadData(
        @Part("text") text: RequestBody,
        @Part("id") id: RequestBody,
        @Part file: MultipartBody.Part?
    ): UploadResponse

    @GET("protocol/get")
    suspend fun getById(
        @Query("id") id: String
    ): DataEntryResponse

    @Streaming
    @GET("protocol/download")
    fun downloadFile(
        @Query("id") id: String
    ): Call<okhttp3.ResponseBody>
}

class MainActivity : ComponentActivity() {
    private val sampleRate = 44100
    private lateinit var apiService: ApiService
    private val coroutineScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var _uploadStatus = mutableStateOf<String?>(null)
    private var _receivedData = mutableStateOf<DataEntryResponse?>(null)
    private var _decoderDebug = mutableStateOf("In attesa di un segnale...")
    private val receivedData: State<DataEntryResponse?> get() = _receivedData
    private val uploadStatus: State<String?> get() = _uploadStatus
    private val decoderDebug: State<String> get() = _decoderDebug
    private val receivedNotifications = mutableListOf<Pair<String, DataEntryResponse?>>()

    private var listeningJob: Job? = null
    private val uploadQueue = Channel<UploadJob>(Channel.UNLIMITED)

    // Variabile per tenere traccia del numero di notifiche nel gruppo
    private var notificationCount = 0

    // 12 frequenze, ognuna rappresenta tre caratteri distinti tramite la durata.
    // 200 ms = primo carattere, 250 ms = secondo carattere, 300 ms = terzo carattere.
    private val charToFreq = mapOf(
        'A' to 1000.0, 'B' to 1000.0, 'C' to 1000.0,
        'D' to 1300.0, 'E' to 1300.0, 'F' to 1300.0,
        'G' to 1600.0, 'H' to 1600.0, 'I' to 1600.0,
        'J' to 1900.0, 'K' to 1900.0, 'L' to 1900.0,
        'M' to 2200.0, 'N' to 2200.0, 'O' to 2200.0,
        'P' to 2500.0, 'Q' to 2500.0, 'R' to 2500.0,
        'S' to 2800.0, 'T' to 2800.0, 'U' to 2800.0,
        'V' to 3100.0, 'W' to 3100.0, 'X' to 3100.0,
        'Y' to 3400.0, 'Z' to 3400.0, '0' to 3400.0,
        '1' to 3700.0, '2' to 3700.0, '3' to 3700.0,
        '4' to 4000.0, '5' to 4000.0, '6' to 4000.0,
        '7' to 4300.0, '8' to 4300.0, '9' to 4300.0
    )

    private val shortDurationMs = 195L
    private val mediumDurationMs = 225L
    private val longDurationMs = 255L
    private val durationToleranceMs = 30L
    private val frequencyToleranceHz = 150.0
    private val toneGapMs = 60L


    private val permissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val allGranted = permissions.all { it.value }
        if (allGranted) {
            // Tutti i permessi concessi, avvia i servizi
            startListening()
            startForegroundService()

            // Assicurati che l'ascolto sia sempre attivo
            ensureListeningIsActive()

            // Avvia automaticamente il widget se il permesso overlay è disponibile
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
                requestOverlayPermission()
            } else {
                startFloatingWidgetService()
                showMainUI()
            }
        } else {
            showPermissionErrorUI()
        }
    }

    private val overlayPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && Settings.canDrawOverlays(this)) {
            startFloatingWidgetService()
            showMainUI()
        } else {
            _uploadStatus.value = "Permesso overlay non concesso - Widget non disponibile"
            showMainUI() // Mostra comunque l'UI principale ma senza widget
        }
    }

    private fun stopWidgetService() {
        val intent = Intent(this, FloatingWidgetService::class.java)
        stopService(intent)
    }
    private fun ensureListeningIsActive() {
        // Verifica se l'ascolto è attivo, se non lo è riavvialo
        if (listeningJob?.isActive != true) {
            if (hasAllPermissions()) {
                startListening()
                _uploadStatus.value = "🔊 Ascolto riattivato"
            }
        }
    }

    private fun showMainUI() {
        setContent {
            DatasoundTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    AppUI()
                }
            }
        }
    }

    private fun showPermissionErrorUI() {
        setContent {
            DatasoundTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(24.dp),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = "Alcuni permessi necessari non sono stati concessi",
                            style = MaterialTheme.typography.headlineSmall,
                            color = MaterialTheme.colorScheme.error
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        Button(
                            onClick = { requestAllPermissions() },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = Color.White
                            )
                        ) {
                            Text("Riprova")
                        }
                    }
                }
            }
        }
    }

    private fun startForegroundService() {
        val serviceIntent = Intent(this, AudioForegroundService::class.java)
        ContextCompat.startForegroundService(this, serviceIntent)
    }

    private fun startFloatingWidgetService() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            return
        }

        val intent = Intent(this, FloatingWidgetService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        _uploadStatus.value = ""
    }

    private fun requestOverlayPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            overlayPermissionLauncher.launch(intent)
        }
    }

    private fun getFileSize(uri: Uri): Long {
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (sizeIndex != -1) {
                cursor.moveToFirst()
                return cursor.getLong(sizeIndex)
            }
        }
        return -1
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        createNotificationChannels()

        val logging = HttpLoggingInterceptor().apply { level = HttpLoggingInterceptor.Level.BODY }
        val client = OkHttpClient.Builder()
            .addInterceptor(logging)
            .build()

        val retrofit = Retrofit.Builder()
            .baseUrl("https://main-7xi7.onrender.com/")
            .client(client)
            .addConverterFactory(GsonConverterFactory.create())
            .build()

        apiService = retrofit.create(ApiService::class.java)

        // Gestisci i dati dalla notifica
        handleNotificationIntent(intent)

        // Verifica se abbiamo già i permessi
        if (hasAllPermissions()) {
            // Se abbiamo già i permessi, mostra direttamente l'interfaccia
            showMainUI()
            startListening()
            startForegroundService()

            // Assicurati che l'ascolto sia sempre attivo
            ensureListeningIsActive()

            // Avvia automaticamente il widget se il permesso overlay è disponibile
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
                requestOverlayPermission()
            } else {
                startFloatingWidgetService()
            }
        } else {
            // Altrimenti, mostra prima la richiesta dei permessi
            requestAllPermissions()
        }

        coroutineScope.launch {
            processUploadQueue()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // Gestisci i nuovi intent quando l'activity è già in foreground
        setIntent(intent)
        handleNotificationIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        // Assicurati che l'ascolto sia attivo quando l'app viene portata in primo piano
        ensureListeningIsActive()

        // Riavvia il widget se necessario
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && Settings.canDrawOverlays(this)) {
            startFloatingWidgetService()
        }
    }

    override fun onResume() {
        super.onResume()
        // Gestisci i dati quando l'app viene portata in primo piano
        handleNotificationIntent(intent)

        // Verifica e riavvia l'ascolto se necessario
        ensureListeningIsActive()

        // Riavvia il widget se necessario
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && Settings.canDrawOverlays(this)) {
            startFloatingWidgetService()
        }
    }

    private fun handleNotificationIntent(intent: Intent?) {
        if (intent?.hasExtra("notification_data") == true) {
            val data = intent.getParcelableExtra<DataEntryResponse>("notification_data")
            if (data != null) {
                _receivedData.value = data
                _uploadStatus.value = "✅ Dati caricati dalla notifica"
                // Mostra i dati nella UI e scrolla alla sezione ricevuti
                coroutineScope.launch {
                    delay(300) // Piccolo delay per permettere alla UI di caricare
                    // Qui potresti aggiungere logica per scrollare alla sezione ricevuti
                }
            }
        }
    }

    private fun hasAllPermissions(): Boolean {
        val requiredPermissions = mutableListOf<String>().apply {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        return requiredPermissions.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestAllPermissions() {
        val permissionsToRequest = mutableListOf<String>().apply {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }.toTypedArray()

        permissionsLauncher.launch(permissionsToRequest)
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val serviceChannel = NotificationChannel(
                "audio_service_channel",
                "Audio Service Channel",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Channel for audio foreground service"
                setSound(null, null)
            }

            // Canale per notifiche con suono (schermo spento)
            val dataChannelWithSound = NotificationChannel(
                "data_channel_with_sound",
                "Data Notifications (With Sound)",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Notifications for received data with sound"
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 300, 200, 300)
                setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION), null)
            }

            // Canale per notifiche senza suono (schermo acceso)
            val dataChannelSilent = NotificationChannel(
                "data_channel_silent",
                "Data Notifications (Silent)",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Notifications for received data without sound"
                enableVibration(false)
                setSound(null, null)
            }

            val notificationManager = getSystemService(NotificationManager::class.java)
            notificationManager.createNotificationChannel(serviceChannel)
            notificationManager.createNotificationChannel(dataChannelWithSound)
            notificationManager.createNotificationChannel(dataChannelSilent)
        }
    }

    private fun isScreenOn(): Boolean {
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT_WATCH) {
            powerManager.isInteractive
        } else {
            @Suppress("DEPRECATION")
            powerManager.isScreenOn
        }
    }

    private fun getContentIntent(data: DataEntryResponse? = null): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            if (data != null) {
                putExtra("notification_data", data)
                // Aggiungi un'azione unica per evitare che Android riutilizzi l'intent
                action = "notification_${System.currentTimeMillis()}"
            }
        }
        return PendingIntent.getActivity(
            this,
            data?.id?.hashCode() ?: Random().nextInt(), // ID unico per ogni notifica
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun showNotification(title: String, message: String, data: DataEntryResponse? = null) {
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notificationId = data?.id?.hashCode() ?: Random().nextInt()

        // Aggiungi la nuova notifica alla lista
        receivedNotifications.add(Pair("$title: $message", data))

        // Mantieni solo le ultime 3 notifiche
        if (receivedNotifications.size > 3) {
            receivedNotifications.removeAt(0)
        }

        // Determina quale canale usare in base allo stato dello schermo
        val channelId = if (isScreenOn()) "data_channel_silent" else "data_channel_with_sound"

        // Crea lo stile per la notifica di gruppo con anteprima
        val inboxStyle = NotificationCompat.InboxStyle()
            .setBigContentTitle("Ultime notifiche")
            .setSummaryText("SoundData Notifiche")

        // Aggiungi le ultime 3 notifiche all'anteprima
        receivedNotifications.takeLast(3).forEach { (msg, _) ->
            inboxStyle.addLine(msg)
        }

        // Crea la notifica individuale
        val individualNotification = NotificationCompat.Builder(this, channelId)
            .setContentTitle(title)
            .setContentText(message)
            .setSmallIcon(android.R.drawable.ic_menu_gallery)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(getContentIntent(data))
            .setGroup("data_group")
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_SUMMARY)
            .addAction(
                android.R.drawable.ic_menu_gallery,
                "Apri",
                getContentIntent(data)
            )
            .build()

        // Crea la notifica di gruppo (summary) con anteprima
        val groupNotification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("SoundData Notifiche")
            .setContentText("${receivedNotifications.size} nuove notifiche")
            .setSmallIcon(android.R.drawable.ic_menu_gallery)
            .setStyle(inboxStyle)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(false)
            .setGroup("data_group")
            .setGroupSummary(true)
            .setContentIntent(getContentIntent())
            .addAction(
                android.R.drawable.ic_menu_gallery,
                "Mostra tutte",
                getContentIntent()
            )
            .build()

        // Mostra le notifiche
        notificationManager.notify(notificationId, individualNotification)
        notificationManager.notify(999, groupNotification)
    }

    private fun showDownloadNotification(title: String, message: String) {
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notificationId = Random().nextInt()

        // Aggiungi la notifica di download alla lista
        receivedNotifications.add(Pair("Download: $message", null))

        // Mantieni solo le ultime 3 notifiche
        if (receivedNotifications.size > 3) {
            receivedNotifications.removeAt(0)
        }

        // Determina quale canale usare in base allo stato dello schermo
        val channelId = if (isScreenOn()) "data_channel_silent" else "data_channel_with_sound"

        // Crea lo stile per la notifica di gruppo con anteprima
        val inboxStyle = NotificationCompat.InboxStyle()
            .setBigContentTitle("Ultime notifiche")
            .setSummaryText("SoundData Download")

        // Aggiungi le ultime 3 notifiche all'anteprima
        receivedNotifications.takeLast(3).forEach { (msg, _) ->
            inboxStyle.addLine(msg)
        }

        // Crea la notifica individuale per il download
        val individualNotification = NotificationCompat.Builder(this, channelId)
            .setContentTitle(title)
            .setContentText(message)
            .setSmallIcon(android.R.drawable.ic_menu_gallery)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setGroup("data_group")
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_SUMMARY)
            .build()

        // Crea la notifica di gruppo (summary) con anteprima
        val groupNotification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("SoundData Download")
            .setContentText("${receivedNotifications.size} nuove notifiche")
            .setSmallIcon(android.R.drawable.ic_menu_gallery)
            .setStyle(inboxStyle)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(false)
            .setGroup("data_group")
            .setGroupSummary(true)
            .setContentIntent(getContentIntent())
            .addAction(
                android.R.drawable.ic_menu_gallery,
                "Mostra tutte",
                getContentIntent()
            )
            .build()

        // Mostra le notifiche
        notificationManager.notify(notificationId, individualNotification)
        notificationManager.notify(999, groupNotification)
    }

    override fun onDestroy() {
        super.onDestroy()
        listeningJob?.cancel()
        coroutineScope.cancel()
    }

    private suspend fun processUploadQueue() {
        for (job in uploadQueue) {
            var attempts = 0
            val maxRetries = 3
            var success = false

            while (attempts < maxRetries && !success) {
                try {
                    uploadData(job.id, job.text, job.fileUri)
                    success = true
                } catch (e: Exception) {
                    attempts++
                    delay(2000L)
                }
            }

            if (!success) {
                withContext(Dispatchers.Main) {
                    _uploadStatus.value = "fallito dopo $maxRetries tentativi"
                }
            }

            job.completion.complete(success)
        }
    }

    private suspend fun uploadData(id: String, text: String, fileUri: Uri?) {
        val textBody = text.toRequestBody("text/plain".toMediaTypeOrNull())
        val idBody = id.toRequestBody("text/plain".toMediaTypeOrNull())

        val filePart = fileUri?.let { uri ->
            val file = copyUriToFile(uri)
            val mimeType = contentResolver.getType(uri) ?: "*/*"
            val requestFile = file.asRequestBody(mimeType.toMediaTypeOrNull())
            MultipartBody.Part.createFormData("file", file.name, requestFile)
        }

        val response = apiService.uploadData(textBody, idBody, filePart)

        withContext(Dispatchers.Main) {
            _uploadStatus.value = "riuscito con id: ${response.id}"
            showNotification("Dati inviati", "ID: ${response.id}")
        }
    }

    @Composable
    fun AppUI(isListening: Boolean = true) {
        var inputText by remember { mutableStateOf("") }
        var fileUri by remember { mutableStateOf<Uri?>(null) }
        var fileName by remember { mutableStateOf<String?>(null) }
        val uploadStatus by this@MainActivity.uploadStatus
        val receivedData by this@MainActivity.receivedData
        val coroutineScope = rememberCoroutineScope()
        val scrollState = rememberScrollState()
        val context = LocalContext.current

        val filePickerLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.GetContent()
        ) { uri: Uri? ->
            uri?.let {
                val size = getFileSize(it)
                if (size > 9 * 1024 * 1024) {
                    _uploadStatus.value = "❌ File troppo grande: massimo 9 MB"
                    fileUri = null
                    fileName = null
                } else {
                    fileUri = it
                    fileName = getFileNameFromUri(it)
                    _uploadStatus.value = null
                }
            }
        }

        val downloadLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.CreateDocument()
        ) { uri ->
            uri?.let { destinationUri ->
                coroutineScope.launch {
                    downloadFile(receivedData?.id ?: "", destinationUri)
                }
            }
        }

        LaunchedEffect(inputText, fileUri) {
            val prefs = context.getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
            prefs.edit()
                .putString("last_input_text", inputText)
                .putString("last_file_uri", fileUri?.toString())
                .apply()
        }

        val colors = MaterialTheme.colorScheme
        val gradientBackground = Brush.linearGradient(
            colors = listOf(Color(0xFFFF5722), Color(0xFFFF6F00)),
            start = Offset(0f, 0f),
            end = Offset(1000f, 1000f)
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scrollState)
                .background(brush = gradientBackground)
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Header con solo logo (rimosso il pulsante widget)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
                modifier = Modifier.fillMaxWidth()
            ) {
                Image(
                    painter = painterResource(R.drawable.logo),
                    contentDescription = "Logo",
                    modifier = Modifier.size(48.dp).padding(end = 12.dp)
                )
                Text(
                    text = "SounData",
                    style = MaterialTheme.typography.headlineMedium.copy(
                        fontWeight = FontWeight.ExtraBold,
                        color = Color.White
                    )
                )
            }

            Box(modifier = Modifier.fillMaxWidth()) {
                OutlinedTextField(
                    value = inputText,
                    onValueChange = { inputText = it },
                    label = { Text("Inserisci testo", color = Color.White.copy(alpha = 0.8f)) },
                    modifier = Modifier.fillMaxWidth(),
                    colors = TextFieldDefaults.colors(
                        focusedContainerColor = Color.Transparent,
                        unfocusedContainerColor = Color.Transparent,
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        focusedIndicatorColor = Color.White,
                        unfocusedIndicatorColor = Color.White.copy(alpha = 0.5f),
                        focusedLabelColor = Color.White,
                        unfocusedLabelColor = Color.White.copy(alpha = 0.5f),
                        cursorColor = Color.White
                    ),
                    shape = RoundedCornerShape(14.dp),
                    singleLine = true
                )
                if (isListening) {
                    Box(
                        modifier = Modifier
                            .size(14.dp)
                            .background(Color(0xFF4CAF50), shape = CircleShape)
                            .align(Alignment.TopEnd)
                            .border(1.dp, Color.White, CircleShape)
                            .offset(x = (-8).dp, y = 8.dp)
                    )
                }
            }

            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = { filePickerLauncher.launch("*/*") },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.secondary,
                        contentColor = Color.White
                    ),
                    shape = RoundedCornerShape(14.dp),
                    elevation = ButtonDefaults.buttonElevation(8.dp)
                ) {
                    Text(
                        text = if (fileUri == null) "SELECT FILE" else "File selezionato: ${fileName ?: "Sconosciuto"}",
                        fontWeight = FontWeight.SemiBold
                    )
                }

                Button(
                    onClick = {
                        coroutineScope.launch {
                            val uniqueId = UUID.randomUUID().toString().take(5).uppercase()
                            val job = UploadJob(uniqueId, inputText, fileUri)
                            uploadQueue.send(job)
                            val success = job.completion.await()

                            if (success) {
                                delay(500)
                                getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
                                    .edit()
                                    .putString("last_id", uniqueId)
                                    .apply()
                                playIdSequence(uniqueId)
                                _uploadStatus.value = "✅ Dati trasmessi, in attesa di ricezione..."
                                showNotification("Dati inviati", "ID: $uniqueId")
                            } else {
                                _uploadStatus.value = "❌ Upload fallito"
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.primary,
                        contentColor = Color.White
                    ),
                    shape = RoundedCornerShape(14.dp),
                    elevation = ButtonDefaults.buttonElevation(8.dp)
                ) {
                    Text("BROADCAST DATA", fontWeight = FontWeight.Bold)
                }
            }

            uploadStatus?.let { status ->
                Text(
                    text = status,
                    color = when {
                        status.contains("❌") -> Color(0xFFEF5350)
                        status.contains("✅") -> Color(0xFF66BB6A)
                        else -> Color.White
                    },
                    style = MaterialTheme.typography.bodyLarge.copy(
                        fontWeight = FontWeight.Medium
                    ),
                    modifier = Modifier.padding(vertical = 4.dp)
                )
            }

            receivedData?.let { data ->
                Column(modifier = Modifier.fillMaxWidth()) {
                    when {
                        data.fileType?.startsWith("image/") == true -> {
                            data.fileUrl?.let { fileUrl ->
                                Column(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalAlignment = Alignment.CenterHorizontally
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 8.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .shadow(
                                                    elevation = 12.dp,
                                                    shape = RoundedCornerShape(8.dp),
                                                    clip = true
                                                )
                                                .background(Color(0x20FFFFFF))
                                        ) {
                                            AsyncImage(
                                                model = fileUrl,
                                                contentDescription = "Immagine ricevuta",
                                                contentScale = ContentScale.Fit,
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .wrapContentHeight()
                                            )
                                        }
                                    }

                                    Button(
                                        onClick = {
                                            val extension = when (data.fileType) {
                                                "image/png" -> "png"
                                                "image/jpeg" -> "jpg"
                                                "image/gif" -> "gif"
                                                else -> "img"
                                            }
                                            val suggestedName = "image_${data.id}.$extension"
                                            downloadLauncher.launch(suggestedName)
                                        },
                                        modifier = Modifier.fillMaxWidth(0.7f),
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = colors.secondary,
                                            contentColor = Color.White
                                        ),
                                        shape = RoundedCornerShape(14.dp),
                                        elevation = ButtonDefaults.buttonElevation(6.dp)
                                    ) {
                                        Text("Scarica immagine", fontWeight = FontWeight.Medium)
                                    }
                                }
                            }
                        }
                    }

                    Column(modifier = Modifier.padding(top = 8.dp)) {
                        Text(
                            text = "TESTO RICEVUTO:",
                            style = MaterialTheme.typography.titleMedium.copy(
                                fontWeight = FontWeight.Bold,
                                color = Color.White
                            ),
                            modifier = Modifier.padding(bottom = 4.dp)
                        )

                        Text(
                            text = data.text,
                            style = MaterialTheme.typography.bodyLarge.copy(
                                color = Color.White,
                                fontWeight = FontWeight.Normal
                            ),
                            modifier = Modifier.padding(bottom = 12.dp)
                        )

                        when {
                            data.fileUrl != null && !(data.fileType?.startsWith("image/") ?: false) -> {
                                Button(
                                    onClick = {
                                        val extension = when (data.fileType) {
                                            "application/pdf" -> "pdf"
                                            "image/*" -> "jpg"
                                            else -> "dat"
                                        }
                                        val suggestedName = "file_${data.id}.$extension"
                                        downloadLauncher.launch(suggestedName)
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = colors.secondary,
                                        contentColor = Color.White
                                    ),
                                    shape = RoundedCornerShape(14.dp),
                                    elevation = ButtonDefaults.buttonElevation(6.dp)
                                ) {
                                    Text(
                                        "Scarica file (${data.fileType ?: "tipo sconosciuto"})",
                                        fontWeight = FontWeight.Medium
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun getFileNameFromUri(uri: Uri): String? {
        return when (uri.scheme) {
            "content" -> contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME))
                else null
            }
            "file" -> uri.lastPathSegment
            else -> null
        }
    }

    private suspend fun downloadFile(id: String, destinationUri: Uri) {
        try {
            withContext(Dispatchers.IO) {
                val response = apiService.downloadFile(id).execute()

                if (!response.isSuccessful) {
                    withContext(Dispatchers.Main) {
                        _uploadStatus.value = "Errore server: ${response.code()}"
                    }
                    return@withContext
                }

                val body = response.body() ?: run {
                    withContext(Dispatchers.Main) {
                        _uploadStatus.value = "Nessun contenuto nel file"
                    }
                    return@withContext
                }

                contentResolver.openOutputStream(destinationUri)?.use { outputStream ->
                    body.byteStream().use { inputStream ->
                        val buffer = ByteArray(8 * 1024) // 8KB buffer
                        var bytesRead: Int
                        var totalBytes = 0L

                        try {
                            while (inputStream.read(buffer).also { bytesRead = it } != -1) {
                                outputStream.write(buffer, 0, bytesRead)
                                totalBytes += bytesRead
                            }
                            outputStream.flush()

                            withContext(Dispatchers.Main) {
                                if (totalBytes > 0) {
                                    _uploadStatus.value = "File scaricato con successo (${totalBytes/1024} KB)"
                                    showDownloadNotification("Download completato", "File salvato (${totalBytes/1024} KB)")
                                } else {
                                    _uploadStatus.value = "File scaricato ma vuoto"
                                }
                            }
                        } catch (e: IOException) {
                            withContext(Dispatchers.Main) {
                                _uploadStatus.value = "Errore scrittura file: ${e.message}"
                            }
                        }
                    }
                } ?: run {
                    withContext(Dispatchers.Main) {
                        _uploadStatus.value = "Errore creazione file"
                    }
                }
            }
        } catch (e: Exception) {
            withContext(Dispatchers.Main) {
                _uploadStatus.value = "Errore durante il download: ${e.message ?: "sconosciuto"}"
            }
        }
    }

    private suspend fun playIdSequence(id: String) = withContext(Dispatchers.IO) {
        val bufferSize = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )

        val audioTrack = AudioTrack(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build(),
            AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build(),
            bufferSize,
            AudioTrack.MODE_STREAM,
            AudioManager.AUDIO_SESSION_ID_GENERATE
        )

        audioTrack.play()
        var totalFramesWritten = 0L

        try {
            id.forEachIndexed { index, char ->
                val freq = charToFreq[char] ?: return@forEachIndexed
                val durationMs = when (char) {
                    in 'A'..'Z' -> when ((char - 'A') % 3) {
                        0 -> shortDurationMs
                        1 -> mediumDurationMs
                        else -> longDurationMs
                    }
                    '0' -> longDurationMs
                    in '1'..'9' -> when ((char - '1') % 3) {
                        0 -> shortDurationMs
                        1 -> mediumDurationMs
                        else -> longDurationMs
                    }
                    else -> return@forEachIndexed
                }

                val samplesPerTone = (sampleRate * durationMs / 1000.0).toInt()
                val buffer = ByteArray(samplesPerTone * 2)

                for (i in 0 until samplesPerTone) {
                    val sample = sin(2 * PI * freq * i / sampleRate)
                    val volume = 0.5
                    val value = (sample * Short.MAX_VALUE * volume).toInt()
                    buffer[i * 2] = (value and 0xFF).toByte()
                    buffer[i * 2 + 1] = ((value shr 8) and 0xFF).toByte()
                }

                var offset = 0
                while (offset < buffer.size) {
                    val written = audioTrack.write(buffer, offset, buffer.size - offset)
                    if (written <= 0) break
                    offset += written
                }

                totalFramesWritten += samplesPerTone.toLong()

                // IMPORTANTE: playbackHeadPosition e' cumulativo.
                // Prima aspettavamo solo samplesPerTone: dal secondo tono
                // in poi la condizione risultava gia' vera e i toni venivano
                // accodati senza un vero intervallo temporale.
                while (audioTrack.playbackHeadPosition.toLong() < totalFramesWritten) {
                    delay(2)
                }

                android.util.Log.d(
                    "SoundataEncoder",
                    "TX char=$char freq=${freq.toInt()} duration=${durationMs}ms frames=$totalFramesWritten"
                )

                // Silenzio reale tra due simboli.
                if (index < id.length - 1) {
                    delay(toneGapMs)
                }
            }
        } finally {
            audioTrack.stop()
            audioTrack.release()
        }
    }

    private fun startListening() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            _uploadStatus.value = "Permesso microfono non concesso"
            return
        }

        listeningJob?.cancel()
        listeningJob = coroutineScope.launch(Dispatchers.Default) {
            val windowSize = 882       // 20 ms a 44.1 kHz
            val hopSize = 441          // 10 ms di avanzamento
            val stableWindows = 2      // 20 ms di conferma prima di accettare un tono
            val silenceConfirmWindows = 2 // 20 ms di silenzio reale per chiudere un tono
            val minimumToneMs = 150L     // elimina impulsi/rumore troppo brevi
            val dropoutMs = 20L          // separa i toni senza fonderli
            val maximumToneMs = 270L    // durata massima ammessa
            val forcedEndGuardMs = 45L  // coda/riverbero prima del tono successivo
            val sequenceResetGapMs = 350L // pausa lunga = nuova sequenza
            val amplitudeThreshold = 0.42
            val dominanceRatio = 1.20

            // Parametri per la chiusura anticipata del tono quando l'energia cala
            // nettamente: evitano che la pausa di 60 ms venga fusa al tono precedente.
            val releaseRatio = 0.65
            val releaseWindows = 1

            // Correzione della latenza introdotta dalla segmentazione delle finestre FFT.
            // Nei test la durata risultava sistematicamente circa 15 ms più lunga.
            val durationCalibrationMs = 15L

            val targetFrequencies = charToFreq.values.distinct().sorted()
            val targetCoefficients = targetFrequencies.map { frequency ->
                2.0 * cos(2.0 * PI * frequency / sampleRate.toDouble())
            }

            fun goertzelAmplitude(buffer: ShortArray, offset: Int, length: Int, coefficient: Double): Double {
                var s1 = 0.0
                var s2 = 0.0
                var i = 0
                while (i < length) {
                    val sample = buffer[offset + i].toDouble() / Short.MAX_VALUE.toDouble()
                    val s0 = sample + coefficient * s1 - s2
                    s2 = s1
                    s1 = s0
                    i++
                }
                val power = maxOf(0.0, s1 * s1 + s2 * s2 - coefficient * s1 * s2)
                return 2.0 * sqrt(power) / length.toDouble()
            }

            data class WindowDetection(
                val frequency: Double,
                val strength: Double
            )

            fun classifyWindow(buffer: ShortArray, offset: Int): WindowDetection? {
                var sumSquares = 0.0
                for (i in 0 until windowSize) {
                    val sample = buffer[offset + i].toDouble() / Short.MAX_VALUE.toDouble()
                    sumSquares += sample * sample
                }
                val rms = sqrt(sumSquares / windowSize.toDouble())
                if (rms < 0.015) return null

                val amplitudes = DoubleArray(targetFrequencies.size)
                for (i in targetFrequencies.indices) {
                    amplitudes[i] = goertzelAmplitude(
                        buffer,
                        offset,
                        windowSize,
                        targetCoefficients[i]
                    )
                }

                var bestIndex = -1
                var secondBest = 0.0
                var bestAmplitude = 0.0
                for (i in amplitudes.indices) {
                    val value = amplitudes[i]
                    if (value > bestAmplitude) {
                        secondBest = bestAmplitude
                        bestAmplitude = value
                        bestIndex = i
                    } else if (value > secondBest) {
                        secondBest = value
                    }
                }

                if (bestIndex < 0) return null

                val normalizedBest = bestAmplitude / rms
                val normalizedSecond = secondBest / rms
                if (normalizedBest < amplitudeThreshold) return null
                if (normalizedBest / (normalizedSecond + 0.000001) < dominanceRatio) return null

                return WindowDetection(
                    frequency = targetFrequencies[bestIndex],
                    strength = normalizedBest
                )
            }

            fun closestAllowedFrequency(frequency: Double): Double? {
                val closest = targetFrequencies.minByOrNull { abs(it - frequency) } ?: return null
                return closest.takeIf { abs(it - frequency) <= frequencyToleranceHz }
            }

            fun decodeChar(frequency: Double, durationMs: Long): Char? {
                val closest = closestAllowedFrequency(frequency) ?: return null
                // L'ordine deve essere identico a quello usato dall'encoder.
                // In particolare 3400 Hz = Y(short), Z(medium), 0(long).
                // L'ordinamento alfabetico metterebbe 0 prima di Y/Z e
                // trasformerebbe un 0 in Z.
                val chars = charToFreq.entries
                    .filter { it.value == closest }
                    .sortedBy { entry ->
                        when (entry.key) {
                            in 'A'..'Z' -> (entry.key - 'A') % 3
                            '0' -> 2
                            in '1'..'9' -> (entry.key - '1') % 3
                            else -> 99
                        }
                    }

                if (chars.size != 3) return null

                // Le tre finestre sono fisse: 180-210, 210-240, 240-270 ms.
                // In particolare 240 ms appartiene SEMPRE a LONG: non usiamo
                // la distanza dal centro, che a 240 ms crea un pareggio 225/255.
                val durationClass = when {
                    durationMs in 180L..209L -> 0
                    durationMs in 210L..239L -> 1
                    durationMs in 240L..270L -> 2
                    else -> return null
                }

                return chars[durationClass].key
            }

            val minBufferSize = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )

            if (minBufferSize <= 0) {
                withContext(Dispatchers.Main) {
                    _uploadStatus.value = "❌ Buffer microfono non valido"
                }
                return@launch
            }

            var audioRecord: AudioRecord? = null

            try {
                val recordBufferSize = maxOf(minBufferSize, 4096)
                audioRecord = AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    recordBufferSize
                )

                if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
                    withContext(Dispatchers.Main) {
                        _uploadStatus.value = "❌ Errore inizializzazione microfono"
                    }
                    return@launch
                }

                val readBuffer = ShortArray(1024)
                val processingBuffer = ShortArray(windowSize)
                var bufferedSamples = 0
                var totalSamples = 0L

                var activeFrequency: Double? = null
                var activeStartSample = 0L
                var lastGoodCenterSample = 0L
                var candidateFrequency: Double? = null
                var candidateCount = 0
                var candidateFirstSample = 0L
                var silenceCount = 0
                var releaseCount = 0
                var activePeakStrength = 0.0
                var ignoreUntilSample = 0L
                val detectedChars = mutableListOf<Char>()
                var toneSequenceNumber = 0
                var lastToneEndSample = -1L

                fun resetCurrentTone() {
                    activeFrequency = null
                    activeStartSample = 0L
                    lastGoodCenterSample = 0L
                    candidateFrequency = null
                    candidateCount = 0
                    candidateFirstSample = 0L
                    silenceCount = 0
                    releaseCount = 0
                    activePeakStrength = 0.0
                }

                suspend fun finishTone(endSample: Long) {
                    val frequency = activeFrequency ?: return
                    if (endSample <= activeStartSample) {
                        resetCurrentTone()
                        return
                    }

                    val measuredDurationMs = ((endSample - activeStartSample) * 1000L) / sampleRate.toLong()
                    // La finestra FFT/overlap sposta leggermente in avanti il bordo
                    // rilevato. Correggiamo la durata prima della classificazione.
                    val durationMs = (measuredDurationMs - durationCalibrationMs).coerceAtLeast(0L)

                    if (durationMs < minimumToneMs) {
                        android.util.Log.d(
                            "SoundataDecoder",
                            "IGNORED NOISE freq=${frequency.toInt()}Hz duration=${durationMs}ms"
                        )
                        resetCurrentTone()
                        return
                    }
                    val decoded = decodeChar(frequency, durationMs)
                    toneSequenceNumber++

                    val durationClass = when {
                        durationMs in 180L..209L -> "SHORT(180-210)"
                        durationMs in 210L..239L -> "MEDIUM(210-240)"
                        durationMs in 240L..270L -> "LONG(240-270)"
                        else -> "OUT_OF_RANGE"
                    }

                    val nearestDuration = listOf(
                        shortDurationMs to "SHORT",
                        mediumDurationMs to "MEDIUM",
                        longDurationMs to "LONG"
                    ).minByOrNull { abs(durationMs - it.first) }
                    val durationDistance = nearestDuration?.let { abs(durationMs - it.first) } ?: -1L
                    val toneDebug = "TONE #$toneSequenceNumber\n" +
                            "Freq: ${frequency.toInt()} Hz\n" +
                            "Durata: ${durationMs} ms (misurata ${measuredDurationMs} ms)\n" +
                            "Classe: $durationClass\n" +
                            "Carattere: ${decoded ?: "INVALID"}\n" +
                            "Distanza durata: ${durationDistance} ms"

                    withContext(Dispatchers.Main) {
                        val previous = _decoderDebug.value
                        val updatedDebug = if (toneSequenceNumber == 1 || previous.contains("ID RILEVATO")) {
                            toneDebug
                        } else {
                            previous + "\n\n" + toneDebug
                        }
                        _decoderDebug.value = updatedDebug.takeLast(4000)
                    }

                    android.util.Log.d(
                        "SoundataDecoder",
                        "TONE #$toneSequenceNumber freq=${frequency.toInt()}Hz duration=${durationMs}ms class=$durationClass decoded=${decoded ?: "INVALID"}"
                    )

                    if (decoded != null) {
                        if (detectedChars.size < 5) {
                            detectedChars.add(decoded)
                            android.util.Log.d(
                                "SoundataDecoder",
                                "CHAR ${detectedChars.size}/5 = $decoded | partial=${detectedChars.joinToString("")}"
                            )
                        }
                    } else {
                        // Un tono non valido annulla la sequenza parziale.
                        android.util.Log.d(
                            "SoundataDecoder",
                            "INVALID TONE -> reset partial=${detectedChars.joinToString("")}"
                        )
                        detectedChars.clear()
                    }

                    lastToneEndSample = endSample
                    resetCurrentTone()
                }

                audioRecord.startRecording()
                if (audioRecord.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    withContext(Dispatchers.Main) {
                        _uploadStatus.value = "❌ Errore avvio registrazione"
                    }
                    return@launch
                }

                withContext(Dispatchers.Main) {
                    _uploadStatus.value = "🔊 Ascolto attivo"
                    _decoderDebug.value = "Ascolto attivo...\nAttendo 5 toni"
                }

                while (isActive) {
                    val read = audioRecord.read(readBuffer, 0, readBuffer.size)
                    if (read <= 0) continue

                    var readOffset = 0
                    while (readOffset < read) {
                        val toCopy = minOf(read - readOffset, windowSize - bufferedSamples)
                        System.arraycopy(readBuffer, readOffset, processingBuffer, bufferedSamples, toCopy)
                        bufferedSamples += toCopy
                        readOffset += toCopy
                        totalSamples += toCopy.toLong()

                        if (bufferedSamples == windowSize) {
                            val windowEndSample = totalSamples
                            val centerSample = windowEndSample - windowSize / 2L
                            val detection = classifyWindow(processingBuffer, 0)
                            val detectedFrequency = detection?.frequency
                            var releasedThisWindow = false

                            if (centerSample < ignoreUntilSample) {
                                candidateFrequency = null
                                candidateCount = 0
                                candidateFirstSample = 0L
                                silenceCount = 0
                                releaseCount = 0
                                releasedThisWindow = true
                            }

                            val currentActiveFrequency = activeFrequency

                            if (!releasedThisWindow && currentActiveFrequency != null && detection != null) {
                                activePeakStrength = maxOf(activePeakStrength, detection.strength)
                                val currentDurationMs =
                                    ((centerSample - activeStartSample) * 1000L) / sampleRate.toLong()

                                // Limite duro del protocollo: nessun tono può superare 270 ms.
                                // Evita che riverbero/musica faccia fondere la pausa di 60 ms
                                // con il tono precedente.
                                if (currentDurationMs >= 270L) {
                                    val endSample = activeStartSample +
                                            (270L * sampleRate.toLong()) / 1000L
                                    android.util.Log.d(
                                        "SoundataDecoder",
                                        "HARD RELEASE freq=${currentActiveFrequency.toInt()}Hz duration=${currentDurationMs}ms"
                                    )
                                    finishTone(endSample)
                                    releasedThisWindow = true
                                }

                                // Se la stessa frequenza rimane numericamente dominante ma
                                // la sua energia cade nettamente rispetto al picco del tono,
                                // consideriamo quella zona come la pausa da 60 ms.
                                val releaseThreshold = activePeakStrength * releaseRatio
                                if (currentDurationMs >= minimumToneMs &&
                                    detection.strength < releaseThreshold
                                ) {
                                    releaseCount++
                                } else {
                                    releaseCount = 0
                                }

                                if (releaseCount >= releaseWindows) {
                                    val endSample = (centerSample - windowSize / 2L)
                                        .coerceAtLeast(activeStartSample)
                                    android.util.Log.d(
                                        "SoundataDecoder",
                                        "ENERGY RELEASE freq=${currentActiveFrequency.toInt()}Hz peak=${"%.2f".format(activePeakStrength)} current=${"%.2f".format(detection.strength)}"
                                    )
                                    finishTone(endSample)
                                    releasedThisWindow = true
                                }
                            }

                            if (!releasedThisWindow && detection != null) {
                                val matched = closestAllowedFrequency(detectedFrequency!!)

                                if (matched != null) {
                                    silenceCount = 0

                                    if (activeFrequency == null) {
                                        if (detectedChars.isNotEmpty() && lastToneEndSample >= 0L) {
                                            val gapSinceLastToneMs = ((centerSample - lastToneEndSample) * 1000L) / sampleRate.toLong()
                                            if (gapSinceLastToneMs >= sequenceResetGapMs) {
                                                android.util.Log.d("SoundataDecoder", "NEW SEQUENCE -> reset partial=${detectedChars.joinToString("")} gap=${gapSinceLastToneMs}ms")
                                                detectedChars.clear()
                                                toneSequenceNumber = 0
                                                withContext(Dispatchers.Main) { _decoderDebug.value += "\n\nRESET SEQUENZA: nuova trasmissione" }
                                            }
                                        }
                                        if (candidateFrequency == matched) {
                                            candidateCount++
                                        } else {
                                            candidateFrequency = matched
                                            candidateCount = 1
                                            candidateFirstSample = centerSample - windowSize / 2L
                                        }

                                        if (candidateCount >= stableWindows) {
                                            activeFrequency = matched
                                            activeStartSample = candidateFirstSample.coerceAtLeast(0L)
                                            lastGoodCenterSample = centerSample
                                            activePeakStrength = detection?.strength ?: 0.0
                                            releaseCount = 0
                                            candidateFrequency = null
                                            candidateCount = 0
                                            candidateFirstSample = 0L
                                        }
                                    } else if (matched == currentActiveFrequency) {
                                        lastGoodCenterSample = centerSample
                                        if (detection != null) {
                                            activePeakStrength = maxOf(activePeakStrength, detection.strength)
                                        }
                                        candidateFrequency = null
                                        candidateCount = 0
                                        candidateFirstSample = 0L
                                    } else {
                                        // Frequenza diversa: non chiudiamo subito il tono.
                                        // Aspettiamo due finestre consecutive della nuova
                                        // frequenza, poi separiamo i due toni.
                                        if (candidateFrequency == matched) {
                                            candidateCount++
                                        } else {
                                            candidateFrequency = matched
                                            candidateCount = 1
                                            candidateFirstSample = centerSample - windowSize / 2L
                                        }

                                        if (candidateCount >= stableWindows) {
                                            // Il nuovo tono è confermato. Il vecchio termina
                                            // prima della prima finestra del nuovo tono.
                                            val transitionSample = (candidateFirstSample - hopSize.toLong())
                                                .coerceAtLeast(activeStartSample)
                                            finishTone(transitionSample)
                                            activeFrequency = matched
                                            activeStartSample = candidateFirstSample.coerceAtLeast(0L)
                                            lastGoodCenterSample = centerSample
                                            activePeakStrength = detection?.strength ?: 0.0
                                            releaseCount = 0
                                            candidateFrequency = null
                                            candidateCount = 0
                                            candidateFirstSample = 0L
                                        }
                                    }
                                }
                            } else if (!releasedThisWindow) {
                                candidateFrequency = null
                                candidateCount = 0
                                candidateFirstSample = 0L

                                if (activeFrequency != null) {
                                    silenceCount++
                                    val silenceMs = ((centerSample - lastGoodCenterSample) * 1000L) / sampleRate.toLong()
                                    if (silenceCount >= silenceConfirmWindows && silenceMs >= dropoutMs) {
                                        // Chiudi sul bordo stimato dell'ultimo blocco realmente
                                        // riconosciuto, senza aggiungere l'intera semilunghezza
                                        // della finestra: evita di trasformare ~255 ms in 290-310 ms.
                                        val endSample = (lastGoodCenterSample + hopSize.toLong())
                                            .coerceAtLeast(activeStartSample)
                                        finishTone(endSample)
                                    }
                                }
                            }

                            if (detectedChars.size == 5) {
                                val detectedId = detectedChars.joinToString("")
                                android.util.Log.d(
                                    "SoundataDecoder",
                                    "FINAL ID = $detectedId | chars=${detectedChars.joinToString("")}"
                                )
                                withContext(Dispatchers.Main) {
                                    _uploadStatus.value = "🔊 ID rilevato: $detectedId"
                                    _decoderDebug.value += "\n\nID RILEVATO: $detectedId"
                                }

                                try {
                                    android.util.Log.d("SoundataDecoder", "REQUEST /protocol/get?id=$detectedId")
                                    withContext(Dispatchers.Main) {
                                        _decoderDebug.value += "\nRICHIESTA SERVER: $detectedId"
                                    }
                                    val data = apiService.getById(detectedId)
                                    _receivedData.value = data
                                    withContext(Dispatchers.Main) {
                                        _uploadStatus.value = "✅ Dati ricevuti con successo"
                                        showNotification("ID Ricevuto", "ID: $detectedId")
                                        showNotification(
                                            "Dati Ricevuti",
                                            "Testo: ${data.text.take(30)}..." +
                                                    (data.fileUrl?.let { "\nContiene file" } ?: ""),
                                            data
                                        )
                                    }
                                } catch (e: Exception) {
                                    withContext(Dispatchers.Main) {
                                        _uploadStatus.value = "❌ Errore recupero dati: ${e.message}"
                                    }
                                } finally {
                                    detectedChars.clear()
                                    resetCurrentTone()
                                }
                            }

                            // Finestra scorrevole: 20 ms con passo 10 ms.
                            System.arraycopy(
                                processingBuffer,
                                hopSize,
                                processingBuffer,
                                0,
                                windowSize - hopSize
                            )
                            bufferedSamples = windowSize - hopSize
                        }
                    }
                }
            } catch (e: SecurityException) {
                withContext(Dispatchers.Main) {
                    _uploadStatus.value = "❌ Permesso microfono revocato"
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    _uploadStatus.value = "❌ Errore ascolto: ${e.message}"
                }
            } finally {
                try {
                    audioRecord?.stop()
                    audioRecord?.release()
                } catch (_: Exception) {
                }
                withContext(Dispatchers.Main) {
                    _uploadStatus.value = "⚠️ Ascolto interrotto"
                }
            }
        }
    }

    private fun copyUriToFile(uri: Uri): File {
        val inputStream = contentResolver.openInputStream(uri) ?: throw IOException("Impossibile aprire uri")
        val tempFile = File(cacheDir, "upload_${System.currentTimeMillis()}.tmp")
        inputStream.use { input ->
            tempFile.outputStream().use { output ->
                input.copyTo(output)
            }
        }
        return tempFile
    }

    private data class Complex(val re: Double, val im: Double) {
        operator fun plus(other: Complex) = Complex(re + other.re, im + other.im)
        operator fun minus(other: Complex) = Complex(re - other.re, im - other.im)
        operator fun times(other: Complex) = Complex(
            re * other.re - im * other.im,
            re * other.im + im * other.re
        )

        fun abs() = sqrt(re * re + im * im)

        companion object {
            fun polar(r: Double, theta: Double) = Complex(r * cos(theta), r * sin(theta))
        }
    }
}

class AudioForegroundService : Service() {
    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = NotificationCompat.Builder(this, "audio_service_channel")
            .setContentTitle("Audio Capture")
            .setContentText("In ascolto per trasmissioni dati...")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setSound(null) // Nessun suono per il servizio in foreground
            .build()

        startForeground(1, notification)
        return START_STICKY
    }
}
