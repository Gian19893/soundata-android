package com.soundata.app

import android.Manifest
import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import kotlin.math.*
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.RingtoneManager
import android.net.Uri
import android.os.*
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import coil.compose.AsyncImage
import com.example.soundata.ui.theme.DatasoundTheme
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.parcelize.Parcelize
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.Call
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.*
import java.io.File
import java.io.IOException
import java.util.Random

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
    suspend fun getById(@Query("id") id: String): DataEntryResponse

    @Streaming
    @GET("protocol/download")
    fun downloadFile(@Query("id") id: String): Call<ResponseBody>
}

class MainActivity : ComponentActivity() {
    private lateinit var apiService: ApiService
    private val coroutineScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val uploadStatus = mutableStateOf<String?>(null)
    private val receivedData = mutableStateOf<DataEntryResponse?>(null)
    private val recentNotifications = mutableListOf<String>()
    private var listeningJob: Job? = null
    private val uploadQueue = Channel<UploadJob>(Channel.UNLIMITED)

    private val permissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        if (permissions.all { it.value }) {
            startListening()
            startAudioService()
            if (canOverlay()) {
                startFloatingWidgetService()
                showMainUI()
            } else {
                requestOverlayPermission()
            }
        } else {
            showPermissionErrorUI()
        }
    }

    private val overlayPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (canOverlay()) startFloatingWidgetService()
        else uploadStatus.value = "Permesso overlay non concesso - Widget non disponibile"
        showMainUI()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        createNotificationChannels()

        val logging = HttpLoggingInterceptor().apply { level = HttpLoggingInterceptor.Level.BODY }
        apiService = Retrofit.Builder()
            .baseUrl("https://main-7xi7.onrender.com/")
            .client(OkHttpClient.Builder().addInterceptor(logging).build())
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(ApiService::class.java)

        handleNotificationIntent(intent)

        if (hasAllPermissions()) {
            showMainUI()
            startListening()
            startAudioService()
            if (canOverlay()) startFloatingWidgetService() else requestOverlayPermission()
        } else {
            permissionsLauncher.launch(requiredPermissions())
        }

        coroutineScope.launch { processUploadQueue() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleNotificationIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        handleNotificationIntent(intent)
        if (listeningJob?.isActive != true && hasAllPermissions()) startListening()
        if (canOverlay()) startFloatingWidgetService()
    }

    override fun onDestroy() {
        super.onDestroy()
        coroutineScope.cancel()
    }

    // ---------- Permessi e servizi ----------

    private fun requiredPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        else arrayOf(Manifest.permission.RECORD_AUDIO)

    private fun hasAllPermissions() = requiredPermissions().all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    private fun canOverlay() =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)

    private fun requestOverlayPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            overlayPermissionLauncher.launch(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
        }
    }

    private fun startAudioService() {
        ContextCompat.startForegroundService(this, Intent(this, AudioForegroundService::class.java))
    }

    private fun startFloatingWidgetService() {
        ContextCompat.startForegroundService(this, Intent(this, FloatingWidgetService::class.java))
    }

    // ---------- Ascolto ----------

    private fun startListening() {
        if (!hasAllPermissions()) return
        listeningJob?.cancel()
        listeningJob = coroutineScope.launch {
            uploadStatus.value = "🔊 Ascolto attivo"
            try {
                SoundProtocol.listen { id -> coroutineScope.launch { fetchData(id) } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                uploadStatus.value = "❌ Errore ascolto: ${e.message}"
            }
        }
    }

    private suspend fun fetchData(id: String) {
        uploadStatus.value = "🔊 ID rilevato: $id"
        try {
            val data = apiService.getById(id)
            receivedData.value = data
            uploadStatus.value = "✅ Dati ricevuti con successo"
            val attachment = if (data.fileUrl != null) "\nContiene file" else ""
            showNotification("Dati Ricevuti", "Testo: ${data.text.take(30)}$attachment", data)
        } catch (e: Exception) {
            uploadStatus.value = "❌ Errore recupero dati: ${e.message}"
        }
    }

    // ---------- Notifiche ----------

    private fun handleNotificationIntent(intent: Intent?) {
        val data = intent?.getParcelableExtra<DataEntryResponse>("notification_data") ?: return
        receivedData.value = data
        uploadStatus.value = "✅ Dati caricati dalla notifica"
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val service = NotificationChannel(
            "audio_service_channel", "Audio Service Channel", NotificationManager.IMPORTANCE_DEFAULT
        ).apply { setSound(null, null) }
        val loud = NotificationChannel(
            "data_channel_with_sound", "Data Notifications (With Sound)", NotificationManager.IMPORTANCE_HIGH
        ).apply {
            enableVibration(true)
            vibrationPattern = longArrayOf(0, 300, 200, 300)
            setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION), null)
        }
        val silent = NotificationChannel(
            "data_channel_silent", "Data Notifications (Silent)", NotificationManager.IMPORTANCE_HIGH
        ).apply {
            enableVibration(false)
            setSound(null, null)
        }
        getSystemService(NotificationManager::class.java)
            .createNotificationChannels(listOf(service, loud, silent))
    }

    private fun contentIntent(data: DataEntryResponse? = null): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            if (data != null) {
                putExtra("notification_data", data)
                action = "notification_${System.currentTimeMillis()}"
            }
        }
        return PendingIntent.getActivity(
            this, data?.id?.hashCode() ?: Random().nextInt(), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun showNotification(title: String, message: String, data: DataEntryResponse? = null) {
        val manager = getSystemService(NotificationManager::class.java)
        recentNotifications.add("$title: $message")
        if (recentNotifications.size > 3) recentNotifications.removeAt(0)

        // Con lo schermo spento la notifica suona, altrimenti no
        val screenOn = (getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive
        val channel = if (screenOn) "data_channel_silent" else "data_channel_with_sound"

        fun builder() = NotificationCompat.Builder(this, channel)
            .setSmallIcon(android.R.drawable.ic_menu_gallery)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setGroup("data_group")

        val style = NotificationCompat.InboxStyle().setBigContentTitle("Ultime notifiche")
        recentNotifications.forEach { style.addLine(it) }

        val single = builder()
            .setContentTitle(title)
            .setContentText(message)
            .setAutoCancel(true)
            .setContentIntent(contentIntent(data))
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_SUMMARY)
            .build()
        val summary = builder()
            .setContentTitle("SoundData Notifiche")
            .setContentText("${recentNotifications.size} nuove notifiche")
            .setStyle(style)
            .setGroupSummary(true)
            .setContentIntent(contentIntent())
            .build()

        manager.notify(data?.id?.hashCode() ?: Random().nextInt(), single)
        manager.notify(999, summary)
    }

    // ---------- Upload e download ----------

    private suspend fun processUploadQueue() {
        for (job in uploadQueue) {
            var success = false
            var attempts = 0
            while (attempts < 3 && !success) {
                try {
                    uploadData(job.id, job.text, job.fileUri)
                    success = true
                } catch (e: Exception) {
                    attempts++
                    delay(2000L)
                }
            }
            job.completion.complete(success)
        }
    }

    private suspend fun uploadData(id: String, text: String, fileUri: Uri?) {
        val filePart = fileUri?.let { uri ->
            val file = copyUriToFile(uri)
            val mime = contentResolver.getType(uri) ?: "*/*"
            MultipartBody.Part.createFormData("file", file.name, file.asRequestBody(mime.toMediaTypeOrNull()))
        }
        val plain = "text/plain".toMediaTypeOrNull()
        apiService.uploadData(text.toRequestBody(plain), id.toRequestBody(plain), filePart)
    }

    private fun copyUriToFile(uri: Uri): File {
        val input = contentResolver.openInputStream(uri) ?: throw IOException("Impossibile aprire uri")
        val temp = File(cacheDir, "upload_${System.currentTimeMillis()}.tmp")
        input.use { source -> temp.outputStream().use { source.copyTo(it) } }
        return temp
    }

    private suspend fun downloadFile(id: String, destination: Uri) {
        try {
            val bytes = withContext(Dispatchers.IO) {
                val response = apiService.downloadFile(id).execute()
                if (!response.isSuccessful) throw IOException("server ${response.code()}")
                val body = response.body() ?: throw IOException("nessun contenuto")
                val output = contentResolver.openOutputStream(destination)
                    ?: throw IOException("impossibile creare il file")
                output.use { out -> body.byteStream().use { it.copyTo(out) } }
            }
            uploadStatus.value = "File scaricato con successo (${bytes / 1024} KB)"
            showNotification("Download completato", "File salvato (${bytes / 1024} KB)")
        } catch (e: Exception) {
            uploadStatus.value = "Errore durante il download: ${e.message}"
        }
    }

    private fun fileInfo(uri: Uri): Pair<String?, Long> {
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val name = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val size = cursor.getColumnIndex(OpenableColumns.SIZE)
                return (if (name >= 0) cursor.getString(name) else null) to
                        (if (size >= 0) cursor.getLong(size) else -1L)
            }
        }
        return uri.lastPathSegment to -1L
    }

    // ---------- Interfaccia ----------

    private fun showMainUI() {
        setContent { DatasoundTheme { Surface(Modifier.fillMaxSize()) { AppUI() } } }
    }

    private fun showPermissionErrorUI() {
        setContent {
            DatasoundTheme {
                Surface(Modifier.fillMaxSize()) {
                    Column(
                        Modifier.fillMaxSize().padding(24.dp),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text("Alcuni permessi necessari non sono stati concessi", color = MaterialTheme.colorScheme.error)
                        Spacer(Modifier.height(16.dp))
                        Button(onClick = { permissionsLauncher.launch(requiredPermissions()) }) { Text("Riprova") }
                    }
                }
            }
        }
    }

    private fun send(text: String, fileUri: Uri?) {
        coroutineScope.launch {
            val id = SoundProtocol.newId()
            val job = UploadJob(id, text, fileUri)
            uploadQueue.send(job)
            if (!job.completion.await()) {
                uploadStatus.value = "❌ Upload fallito"
                return@launch
            }
            getSharedPreferences("app_prefs", Context.MODE_PRIVATE).edit().putString("last_id", id).apply()
            delay(500)
            SoundProtocol.play(id)
            uploadStatus.value = "✅ Dati trasmessi, in attesa di ricezione..."
            showNotification("Dati inviati", "ID: $id")
        }
    }

    @Composable
    private fun ActionButton(label: String, color: Color, onClick: () -> Unit) {
        Button(
            onClick = onClick,
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.buttonColors(containerColor = color, contentColor = Color.White),
            shape = RoundedCornerShape(14.dp),
            elevation = ButtonDefaults.buttonElevation(8.dp)
        ) { Text(label, fontWeight = FontWeight.SemiBold) }
    }

    @Composable
    fun AppUI(isListening: Boolean = true) {
        var inputText by remember { mutableStateOf("") }
        var fileUri by remember { mutableStateOf<Uri?>(null) }
        var fileName by remember { mutableStateOf<String?>(null) }
        val colors = MaterialTheme.colorScheme

        val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            if (uri != null) {
                val (name, size) = fileInfo(uri)
                val tooBig = size > 9 * 1024 * 1024
                fileUri = if (tooBig) null else uri
                fileName = if (tooBig) null else name
                uploadStatus.value = if (tooBig) "❌ File troppo grande: massimo 9 MB" else null
            }
        }

        val downloader = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument()) { uri ->
            val id = receivedData.value?.id
            if (uri != null && id != null) coroutineScope.launch { downloadFile(id, uri) }
        }

        LaunchedEffect(inputText, fileUri) {
            getSharedPreferences("app_prefs", Context.MODE_PRIVATE).edit()
                .putString("last_input_text", inputText)
                .putString("last_file_uri", fileUri?.toString())
                .apply()
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .background(
                    Brush.linearGradient(
                        listOf(Color(0xFFFF5722), Color(0xFFFF6F00)), Offset.Zero, Offset(1000f, 1000f)
                    )
                )
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Image(painterResource(R.drawable.logo), "Logo", Modifier.size(48.dp).padding(end = 12.dp))
                Text(
                    "SounData",
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.ExtraBold,
                    color = Color.White
                )
            }

            Box(Modifier.fillMaxWidth()) {
                OutlinedTextField(
                    value = inputText,
                    onValueChange = { inputText = it },
                    label = { Text("Inserisci testo") },
                    modifier = Modifier.fillMaxWidth(),
                    colors = TextFieldDefaults.colors(
                        focusedContainerColor = Color.Transparent,
                        unfocusedContainerColor = Color.Transparent,
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        focusedIndicatorColor = Color.White,
                        unfocusedIndicatorColor = Color.White.copy(alpha = 0.5f),
                        focusedLabelColor = Color.White,
                        unfocusedLabelColor = Color.White.copy(alpha = 0.7f),
                        cursorColor = Color.White
                    ),
                    shape = RoundedCornerShape(14.dp),
                    singleLine = true
                )
                if (isListening) {
                    Box(
                        Modifier
                            .align(Alignment.TopEnd)
                            .offset(x = (-8).dp, y = 8.dp)
                            .size(14.dp)
                            .background(Color(0xFF4CAF50), CircleShape)
                            .border(1.dp, Color.White, CircleShape)
                    )
                }
            }

            ActionButton(
                if (fileUri == null) "SELECT FILE" else "File selezionato: ${fileName ?: "Sconosciuto"}",
                colors.secondary
            ) { filePicker.launch("*/*") }
            ActionButton("BROADCAST DATA", colors.primary) { send(inputText, fileUri) }

            uploadStatus.value?.let { status ->
                Text(
                    status,
                    color = when {
                        "❌" in status -> Color(0xFFEF5350)
                        "✅" in status -> Color(0xFF66BB6A)
                        else -> Color.White
                    }
                )
            }

            receivedData.value?.let { data ->
                val isImage = data.fileType?.startsWith("image/") == true
                if (isImage && data.fileUrl != null) {
                    AsyncImage(
                        model = data.fileUrl,
                        contentDescription = "Immagine ricevuta",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxWidth().shadow(12.dp, RoundedCornerShape(8.dp), clip = true)
                    )
                }
                Text("TESTO RICEVUTO:", fontWeight = FontWeight.Bold, color = Color.White)
                SelectionText(data.text)
                if (data.fileUrl != null) {
                    ActionButton(
                        if (isImage) "Scarica immagine" else "Scarica file (${data.fileType ?: "tipo sconosciuto"})",
                        colors.secondary
                    ) {
                        val extension = when (data.fileType) {
                            "image/png" -> "png"
                            "image/jpeg" -> "jpg"
                            "image/gif" -> "gif"
                            "application/pdf" -> "pdf"
                            else -> "dat"
                        }
                        downloader.launch("file_${data.id}.$extension")
                    }
                }
            }
        }
    }

    @Composable
    private fun SelectionText(text: String) {
        androidx.compose.foundation.text.selection.SelectionContainer {
            Text(text, color = Color.White)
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
            .setSound(null)
            .build()
        startForeground(1, notification)
        return START_STICKY
    }
}

/**
 * Preambolo a 4800 Hz, poi 5 caratteri (0-9, A-Z) + 1 di controllo.
 * Una frequenza per carattere, durata fissa: il ricevitore legge il centro di ogni slot.
 */
object SoundProtocol {
    private const val SAMPLE_RATE = 44100
    const val ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ"
    private const val PREAMBLE_HZ = 4800.0
    private const val LENGTH = 5
    private const val WINDOW = 882
    private const val HOP = 441
    private val FREQS = DoubleArray(36) { 1000.0 + it * 100.0 }

    fun newId(): String = (1..LENGTH).map { ALPHABET.random() }.joinToString("")

    private fun samples(ms: Int) = SAMPLE_RATE * ms / 1000
    private val PREAMBLE = samples(200)
    private val GAP = samples(80)
    private val TONE = samples(120)
    private val SLOT = samples(200)

    private fun checksum(v: IntArray): Int {
        var sum = 0
        // Pesi primi con 36: ogni singolo carattere errato viene scoperto
        val weights = intArrayOf(1, 5, 7, 11, 13)
        for (i in 0 until LENGTH) sum += weights[i] * v[i]
        return sum % ALPHABET.length
    }

    private fun encode(id: String): ShortArray {
        require(id.length == LENGTH && id.all { it in ALPHABET }) { "ID non valido: $id" }
        val values = IntArray(LENGTH) { ALPHABET.indexOf(id[it]) }
        val symbols = values + checksum(values)

        // 300 ms di silenzio iniziale per le casse che si "svegliano" in ritardo
        val lead = samples(300)
        val pcm = ShortArray(lead + PREAMBLE + GAP + SLOT * symbols.size + samples(200))

        fun tone(start: Int, length: Int, hz: Double) {
            val ramp = samples(5).toDouble()
            for (i in 0 until length) {
                val envelope = min(1.0, min(i, length - 1 - i) / ramp)
                val value = sin(2 * PI * hz * i / SAMPLE_RATE) * envelope * 0.6
                pcm[start + i] = (value * Short.MAX_VALUE).toInt().toShort()
            }
        }

        tone(lead, PREAMBLE, PREAMBLE_HZ)
        symbols.forEachIndexed { k, s -> tone(lead + PREAMBLE + GAP + k * SLOT, TONE, FREQS[s]) }
        return pcm
    }

    /** Suona tutta la sequenza da un unico buffer: tempi esatti al campione. */
    suspend fun play(id: String) = withContext(Dispatchers.IO) {
        val pcm = encode(id)
        val track = AudioTrack(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build(),
            AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build(),
            pcm.size * 2,
            AudioTrack.MODE_STATIC,
            AudioManager.AUDIO_SESSION_ID_GENERATE
        )
        try {
            track.write(pcm, 0, pcm.size)
            track.play()
            delay(pcm.size * 1000L / SAMPLE_RATE + 500)
        } finally {
            track.release()
        }
    }

    /** Ascolta finché la coroutine non viene cancellata. */
    @SuppressLint("MissingPermission")
    suspend fun listen(onId: (String) -> Unit) = withContext(Dispatchers.IO) {
        val min = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        check(min > 0) { "Buffer microfono non valido" }

        val record = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(min * 4, 16384)
        )
        try {
            check(record.state == AudioRecord.STATE_INITIALIZED) { "Microfono non inizializzato" }
            record.startRecording()
            val decoder = Decoder()
            val buffer = ShortArray(1024)
            while (isActive) {
                val read = record.read(buffer, 0, buffer.size)
                check(read >= 0) { "Errore microfono $read" }
                decoder.feed(buffer, read)?.let(onId)
            }
        } finally {
            record.release()
        }
    }

    private class Decoder {
        private val ring = ShortArray(SAMPLE_RATE * 3)
        private var total = 0L
        private var hits = 0
        private var misses = 0
        private var firstHit = 0L
        private var onset = -1L

        fun feed(input: ShortArray, count: Int): String? {
            var result: String? = null
            for (i in 0 until count) {
                ring[(total % ring.size).toInt()] = input[i]
                total++
                if (onset < 0) {
                    if (total % HOP == 0L && total >= WINDOW) searchPreamble()
                } else if (total >= onset + PREAMBLE + GAP + SLOT * (LENGTH + 1)) {
                    decode()?.let { result = it }
                    onset = -1L
                }
            }
            return result
        }

        private fun sample(index: Long) =
            ring[(index % ring.size).toInt()] / 32768.0

        private fun rms(from: Long, length: Int): Double {
            var sum = 0.0
            for (i in 0 until length) sum += sample(from + i).pow(2)
            return sqrt(sum / length)
        }

        // Goertzel
        private fun amplitude(from: Long, length: Int, hz: Double): Double {
            val c = 2.0 * cos(2.0 * PI * hz / SAMPLE_RATE)
            var s1 = 0.0
            var s2 = 0.0
            for (i in 0 until length) {
                val s0 = sample(from + i) + c * s1 - s2
                s2 = s1
                s1 = s0
            }
            return 2.0 * sqrt(max(0.0, s1 * s1 + s2 * s2 - c * s1 * s2)) / length
        }

        private fun searchPreamble() {
            val from = total - WINDOW
            val level = rms(from, WINDOW)
            val hit = level > 0.005 && amplitude(from, WINDOW, PREAMBLE_HZ) > 0.7 * level
            if (hit) {
                if (hits == 0) firstHit = total
                hits++
                misses = 0
                if (hits >= 12) {
                    onset = firstHit - samples(5)
                    hits = 0
                }
            } else if (hits > 0 && ++misses > 2) {
                hits = 0
                misses = 0
            }
        }

        private fun decode(): String? {
            val values = IntArray(LENGTH + 1)
            val length = samples(60)
            for (k in values.indices) {
                val from = onset + PREAMBLE + GAP + k * SLOT + samples(35)
                val level = rms(from, length)
                if (level < 0.005) return null

                val amps = DoubleArray(FREQS.size) { amplitude(from, length, FREQS[it]) }
                var best = 0
                for (i in amps.indices) if (amps[i] > amps[best]) best = i
                var second = 0.0
                for (i in amps.indices) if (i != best) second = max(second, amps[i])

                if (amps[best] < 0.35 * level || amps[best] < 1.3 * second) return null
                values[k] = best
            }
            if (checksum(values) != values[LENGTH]) return null
            return (0 until LENGTH).map { ALPHABET[values[it]] }.joinToString("")
        }
    }
}