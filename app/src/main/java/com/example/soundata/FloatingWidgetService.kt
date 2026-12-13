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
import android.net.Uri
import android.graphics.PixelFormat
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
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
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.math.sin
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.UUID

class FloatingWidgetService : Service() {

    // IDENTICO ALLA MAIN ACTIVITY
    private val sampleRate = 44100
    private val shortDurationMs = 195L
    private val mediumDurationMs = 225L
    private val longDurationMs = 255L
    private val toneGapMs = 60L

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

    private var windowManager: WindowManager? = null
    private var floatingButton: View? = null
    private var isPlaying = false

    // DECODER IDENTICO ALLA MAIN ACTIVITY
    private val frequencyToleranceHz = 150.0
    private val listeningScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val uploadScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var listeningJob: Job? = null
    private var uploadJob: Job? = null
    private var decoderDebug = ""
    private lateinit var apiService: ApiService

    private fun widgetStatus(message: String) {
        android.util.Log.d("SoundataWidgetDecoder", message)
    }


    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startAsForegroundService()

        val retrofit = Retrofit.Builder()
            .baseUrl("https://main-7xi7.onrender.com/")
            .addConverterFactory(GsonConverterFactory.create())
            .build()

        apiService = retrofit.create(ApiService::class.java)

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
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun startAsForegroundService() {
        val openIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            1001,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or pendingIntentImmutableFlag()
        )

        val notification: Notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, "soundata_widget_channel")
                .setContentTitle("Soundata")
                .setContentText("Widget audio attivo")
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentIntent(pendingIntent)
                .setOngoing(true)
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setContentTitle("Soundata")
                .setContentText("Widget audio attivo")
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentIntent(pendingIntent)
                .setOngoing(true)
                .build()
        }

        startForeground(1001, notification)
    }

    private fun pendingIntentImmutableFlag(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_IMMUTABLE
        } else {
            0
        }
    }

    private fun showFloatingButton() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            return
        }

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
            if (!dragging) {
                playLastId()
            }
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

                    if (abs(dx) > 8 || abs(dy) > 8) {
                        dragging = true
                    }

                    val screenWidth = resources.displayMetrics.widthPixels
                    val screenHeight = resources.displayMetrics.heightPixels
                    val viewWidth = floatingView.width
                    val viewHeight = floatingView.height

                    val maxX = (screenWidth - viewWidth).coerceAtLeast(0)
                    val maxY = (screenHeight - viewHeight).coerceAtLeast(0)

                    params.x = (initialX + dx).coerceIn(0, maxX)
                    params.y = (initialY + dy).coerceIn(0, maxY)

                    wm.updateViewLayout(floatingView, params)
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (!dragging) {
                        view.performClick()
                    }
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

    private fun startListening() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            widgetStatus("Permesso microfono non concesso")
            return
        }

        listeningJob?.cancel()
        listeningJob = listeningScope.launch(Dispatchers.Default) {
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
                    widgetStatus("❌ Buffer microfono non valido")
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
                        widgetStatus("❌ Errore inizializzazione microfono")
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
                        val previous = decoderDebug
                        val updatedDebug = if (toneSequenceNumber == 1 || previous.contains("ID RILEVATO")) {
                            toneDebug
                        } else {
                            previous + "\n\n" + toneDebug
                        }
                        decoderDebug = updatedDebug.takeLast(4000)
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
                        widgetStatus("❌ Errore avvio registrazione")
                    }
                    return@launch
                }

                withContext(Dispatchers.Main) {
                    widgetStatus("🔊 Ascolto attivo")
                    decoderDebug = "Ascolto attivo...\nAttendo 5 toni"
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
                                                withContext(Dispatchers.Main) { decoderDebug += "\n\nRESET SEQUENZA: nuova trasmissione" }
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
                                    widgetStatus("🔊 ID rilevato: $detectedId")
                                    decoderDebug += "\n\nID RILEVATO: $detectedId"
                                }

                                try {
                                    android.util.Log.d("SoundataDecoder", "REQUEST /protocol/get?id=$detectedId")
                                    withContext(Dispatchers.Main) {
                                        decoderDebug += "\nRICHIESTA SERVER: $detectedId"
                                    }
                                    val data = apiService.getById(detectedId)
                                    withContext(Dispatchers.Main) {
                                        widgetStatus("✅ Dati ricevuti con successo")
                                        showWidgetDataNotification(data)
                                    }
                                } catch (e: Exception) {
                                    withContext(Dispatchers.Main) {
                                        widgetStatus("❌ Errore recupero dati: ${e.message}")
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
                    widgetStatus("❌ Permesso microfono revocato")
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    widgetStatus("❌ Errore ascolto: ${e.message}")
                }
            } finally {
                try {
                    audioRecord?.stop()
                    audioRecord?.release()
                } catch (_: Exception) {
                }
                withContext(Dispatchers.Main) {
                    widgetStatus("⚠️ Ascolto interrotto")
                }
            }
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

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(
                    "soundata_widget_data",
                    "Soundata dati ricevuti",
                    NotificationManager.IMPORTANCE_HIGH
                )
            )
        }

        val contentIntent = getDataContentIntent(data)

        val notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, "soundata_widget_data")
                .setContentTitle("Dati Ricevuti")
                .setContentText(message.replace("\n", " "))
                .setStyle(Notification.BigTextStyle().bigText(message))
                .setSmallIcon(android.R.drawable.ic_menu_gallery)
                .setPriority(Notification.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(contentIntent)
                .addAction(
                    android.R.drawable.ic_menu_gallery,
                    "Apri",
                    contentIntent
                )
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setContentTitle("Dati Ricevuti")
                .setContentText(message.replace("\n", " "))
                .setStyle(Notification.BigTextStyle().bigText(message))
                .setSmallIcon(android.R.drawable.ic_menu_gallery)
                .setPriority(Notification.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(contentIntent)
                .addAction(
                    android.R.drawable.ic_menu_gallery,
                    "Apri",
                    contentIntent
                )
                .build()
        }

        manager.notify(data.id.hashCode(), notification)
    }

    /*
     * USA ESCLUSIVAMENTE LO STESSO ID CHE LA MAIN SALVA DOPO L'UPLOAD:
     * app_prefs -> last_id
     *
     * Non legge dati ricevuti precedentemente, quindi non può scegliere
     * un vecchio ID ricevuto.
     */
    /**
     * Il Widget crea una NUOVA trasmissione usando esattamente il contenuto
     * preparato nella MainActivity: last_input_text + last_file_uri.
     *
     * Non usa last_id, last_scanned_id o dati ricevuti in precedenza per
     * decidere quale contenuto trasmettere. Ad ogni pressione:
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

        val fileUri = fileUriString?.takeIf { it.isNotBlank() }?.let {
            try { Uri.parse(it) } catch (_: Exception) { null }
        }

        val newId = UUID.randomUUID().toString().take(5).uppercase(Locale.ROOT)

        if (uploadJob?.isActive == true) {
            Toast.makeText(this, "Trasmissione già in corso", Toast.LENGTH_SHORT).show()
            return
        }

        isPlaying = true
        Toast.makeText(this, "Invio dati...", Toast.LENGTH_SHORT).show()

        uploadJob = uploadScope.launch {
            try {
                uploadDataForWidget(newId, text, fileUri)

                getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
                    .edit()
                    .putString("last_id", newId)
                    .apply()

                android.util.Log.d(
                    "SoundataWidget",
                    "UPLOAD OK id=$newId -> avvio trasmissione acustica"
                )

                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        this@FloatingWidgetService,
                        "ID $newId - trasmissione",
                        Toast.LENGTH_SHORT
                    ).show()
                }

                playIdSequence(newId)
            } catch (e: Exception) {
                android.util.Log.e(
                    "SoundataWidget",
                    "UPLOAD FALLITO id=$newId",
                    e
                )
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

    private suspend fun uploadDataForWidget(
        id: String,
        text: String,
        fileUri: Uri?
    ) {
        val textBody = text.toRequestBody("text/plain".toMediaTypeOrNull())
        val idBody = id.toRequestBody("text/plain".toMediaTypeOrNull())

        val filePart = fileUri?.let { uri ->
            val file = copyUriToCache(uri)
            val mimeType = contentResolver.getType(uri) ?: "*/*"
            val requestFile = file.asRequestBody(mimeType.toMediaTypeOrNull())
            MultipartBody.Part.createFormData(
                "file",
                file.name,
                requestFile
            )
        }

        val response = apiService.uploadData(textBody, idBody, filePart)

        if (response.id.isBlank()) {
            throw IOException("Il server non ha restituito un ID valido")
        }
    }

    private fun copyUriToCache(uri: Uri): File {
        val inputStream = contentResolver.openInputStream(uri)
            ?: throw IOException("Impossibile aprire il file selezionato")

        val extension = contentResolver.getType(uri)
            ?.substringAfterLast('/', "bin")
            ?.takeIf { it.length in 1..8 }
            ?: "bin"

        val tempFile = File(
            cacheDir,
            "widget_upload_${System.currentTimeMillis()}.$extension"
        )

        inputStream.use { input ->
            tempFile.outputStream().use { output ->
                input.copyTo(output)
            }
        }

        return tempFile
    }

    private fun durationForChar(char: Char): Long? {
        return when (char) {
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

            else -> null
        }
    }

    /*
     * TRASMETTITORE IDENTICO ALLA MAIN ACTIVITY:
     * - 44100 Hz
     * - AudioTrack MONO 16 bit
     * - volume 0.5
     * - 195 / 225 / 255 ms
     * - 60 ms tra i toni
     * - attesa cumulativa playbackHeadPosition
     */
    private fun playIdSequence(id: String) {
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

                while (audioTrack.playbackHeadPosition.toLong() < totalFramesWritten) {
                    Thread.sleep(2)
                }

                android.util.Log.d(
                    "SoundataWidget",
                    "TX char=$char freq=${freq.toInt()} duration=${durationMs}ms frames=$totalFramesWritten"
                )

                if (index < id.length - 1) {
                    Thread.sleep(toneGapMs)
                }
            }
        } finally {
            try { audioTrack.stop() } catch (_: Exception) {}
            audioTrack.release()
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Se l'utente chiude Soundata dal menu delle app recenti,
        // chiude anche il servizio e quindi il widget flottante.
        android.util.Log.d("SoundataWidget", "App chiusa: arresto widget")
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        uploadJob?.cancel()
        uploadScope.cancel()
        listeningJob?.cancel()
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
