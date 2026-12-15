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
 * Protocollo di decodifica: preambolo a 4800 Hz, poi 5 caratteri (0-9, A-Z)
 * + 1 di controllo, una frequenza per carattere (36 frequenze, 1000-4500 Hz,
 * passo 100 Hz), tono fisso di 120 ms. La frequenza viene letta da un
 * piccolo modello addestrato (pesi incorporati), piu' robusto di una
 * semplice soglia in presenza di eco.
 */
object SoundProtocol {
    private const val SAMPLE_RATE = 44100
    const val ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ"
    private const val PREAMBLE_HZ = 4800.0
    private const val LENGTH = 5
    private val FREQS = DoubleArray(36) { 1000.0 + it * 100.0 }
    private val WEIGHTS_CHK = intArrayOf(1, 5, 7, 11, 13)

    private fun samples(ms: Int) = SAMPLE_RATE * ms / 1000
    private val LEAD = samples(100)
    private val PREAMBLE = samples(200)
    private val GAP = samples(80)
    private val TONE = samples(120)
    private val SLOT = samples(200)
    private val TAIL = samples(100)

    fun newId(): String = (1..LENGTH).map { ALPHABET.random() }.joinToString("")

    private fun checksum(v: IntArray): Int {
        var sum = 0
        for (i in 0 until LENGTH) sum += WEIGHTS_CHK[i] * v[i]
        return sum % 36
    }

    private fun encode(id: String): ShortArray {
        require(id.length == LENGTH && id.all { it in ALPHABET }) { "ID non valido: $id" }
        val values = IntArray(LENGTH) { ALPHABET.indexOf(id[it]) }
        val symbols = values + checksum(values)

        val pcm = ShortArray(LEAD + PREAMBLE + GAP + symbols.size * SLOT + TAIL)

        fun tone(start: Int, length: Int, hz: Double) {
            val ramp = samples(5).toDouble()
            for (i in 0 until length) {
                val envelope = min(1.0, min(i, length - 1 - i) / ramp)
                val value = sin(2 * PI * hz * i / SAMPLE_RATE) * envelope * 0.6
                pcm[start + i] = (value * Short.MAX_VALUE).toInt().toShort()
            }
        }

        tone(LEAD, PREAMBLE, PREAMBLE_HZ)
        symbols.forEachIndexed { k, sym -> tone(LEAD + PREAMBLE + GAP + k * SLOT, TONE, FREQS[sym]) }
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
            delay(pcm.size * 1000L / SAMPLE_RATE + 300)
        } finally {
            track.release()
        }
    }

    /** Ascolta finche' la coroutine non viene cancellata. */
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
                    if (total % 441 == 0L && total >= 882) searchPreamble()
                } else if (total >= onset + PREAMBLE + GAP + SLOT * (LENGTH + 1)) {
                    decode()?.let { result = it }
                    onset = -1L
                }
            }
            return result
        }

        private fun sample(index: Long) = ring[(index % ring.size).toInt()] / 32768.0

        private fun rms(from: Long, length: Int): Double {
            var sum = 0.0
            for (i in 0 until length) sum += sample(from + i).let { it * it }
            return sqrt(sum / length)
        }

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
            val from = total - 882
            val level = rms(from, 882)
            val hit = level > 0.005 && amplitude(from, 882, PREAMBLE_HZ) > 0.7 * level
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

        /** Legge la frequenza di un carattere con il modello addestrato (36 uscite). */
        private fun readSymbol(start: Long): Int? {
            val winLen = samples(80)
            val level = rms(start, winLen)
            if (level < 0.005) return null

            val amps = DoubleArray(FREQS.size)
            for (i in FREQS.indices) {
                for (offset in -45..45 step 15) {
                    val a = amplitude(start, winLen, FREQS[i] + offset)
                    if (a > amps[i]) amps[i] = a
                }
            }
            val maxAmp = amps.max()
            if (maxAmp < 0.2 * level) return null

            val input = DoubleArray(FREQS.size) { amps[it] / maxAmp }
            val hidden = DoubleArray(HIDDEN) { h ->
                var sum = WEIGHTS[FREQS.size * HIDDEN + h].toDouble()
                for (i in FREQS.indices) sum += input[i] * WEIGHTS[i * HIDDEN + h]
                max(0.0, sum)
            }
            val second = FREQS.size * HIDDEN + HIDDEN
            var best = 0
            var bestScore = Double.NEGATIVE_INFINITY
            for (c in 0 until 36) {
                var sum = WEIGHTS[second + HIDDEN * 36 + c].toDouble()
                for (h in 0 until HIDDEN) sum += hidden[h] * WEIGHTS[second + h * 36 + c]
                if (sum > bestScore) { bestScore = sum; best = c }
            }
            return best
        }

        private fun decode(): String? {
            val values = IntArray(LENGTH + 1)
            for (k in values.indices) {
                val start = onset + PREAMBLE + GAP + k * SLOT + samples(20)
                values[k] = readSymbol(start) ?: return null
            }
            if (checksum(values) != values[LENGTH]) return null
            return (0 until LENGTH).map { ALPHABET[values[it]] }.joinToString("")
        }
    }

    private const val HIDDEN = 64

    private val WEIGHTS: FloatArray by lazy {
        val bytes = android.util.Base64.decode(MODEL.joinToString(""), android.util.Base64.DEFAULT)
        val floats = java.nio.ByteBuffer.wrap(bytes)
            .order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .asFloatBuffer()
        FloatArray(floats.remaining()).also { floats.get(it) }
    }

    private val MODEL = arrayOf(
        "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",
        "vgFEMz4t+Og+Nuojv6rlOD+20gC/zdBIPtc0wz5d68Y+8S8nv2Nm6j5CVw+/K4xsPkLyyL7dHmw8uJVJPvPbnT59vZM+LHTtvnFz",
        "fL1WJu2+J2nMvn5YLj1jCRo/Tn8vvwUHbL+7Afs+WNl+vMY1nD7vvwG+7YzvPsmCAD5Ch+Q+IEQIv65h8r4fPE2+oEgGPxV5mT0w",
        "Toy+2SXMvsqR7b5WgSy/RlAxPkmN5r6p2Ja+vzrmvo4tIb6Ojao+vZ7ZPnUqML97cik+G/KOPVFawz43MxU/FVHlPkmbET/3QJU9",
        "ogEZvsHmBT+axii/x84Pv5aq+74U1q8+/MA/PgPPAb8nA0A/HYs1vo7u6z69g7s9JqcXPyGaAr5WRRw/vWGEvu6mAL/FJgC/uvfW",
        "vjmsUT2fjNy9i37vvjIjEj+P4so+VnAUvdrX5j5N6t2+7sv2Pq9wGb+2MN2+RJ0Mv9sx8b7W4R0/ejucPlhwjL4sMBY+bX/MviOy",
        "+T54vzw+k/HdPqDcrD6iQAM/hWTLPp8HOD/7oti+o+rxvq4gBL9WHyA9LLQQvz+f0L4tKmg+99CLPn5Nz75rpYw9+DoNP+eBND8A",
        "1No9wq0oPwme2r4l8me+3RFDvrUDgbvBJrQ+AUHqvn5dxb4fEa4+KFmHPoAp277P7eu+Jk5FPomuMD6aCk2+eACFPjchLj67Sx4/",
        "/ZuJPiqgRr7sUEy+LbMePoBfnr7S5p6+MxDMvuXB6b5Nfty+q1OVvS4ILTtHLDK+p2SIvpQIV75Kytu+nRm+vaH59r7NZ7I+tIOT",
        "vn5lpL5qgJ4+i233vj0PCT+7JuW+y5gEP6zu/z7k19g+WZcHv3Twer445zi+zeMLPm+6lj6whMi+8yLIPhV79T5OUa0+c/htPqma",
        "+z5Kd9y+FGOtvl3Iwr5WzPK9+3+4vmbxoz5wTOs+12OLvaLoLz6as6q+nQH3PqctI7zD/Aw/7oCCvoNYVT6fgyU+AE6HvmXauz6M",
        "I6M+LAV/Pi976D4/PDg+b4cdvzYQVj6yMrs+DVV6vbvFwr5Vbfa+EELxvl+zir5yrWK+qc0mvflzOb8LRB+9+bzqvtL93T1ZGea+",
        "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",
        "dPy9OvU2Pg=="
    )
}