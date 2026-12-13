package com.soundata.app

import kotlin.math.*
import kotlinx.coroutines.*

class EnhancedPatternMatcher {
    private val charToFreq = mapOf(
        'A' to 900.0, 'B' to 1000.0, 'C' to 1100.0, 'D' to 1200.0, 'E' to 1300.0,
        'F' to 1400.0, 'G' to 1500.0, 'H' to 1600.0, 'I' to 1700.0, 'J' to 1800.0,
        'K' to 1900.0, 'L' to 2000.0, 'M' to 2100.0, 'N' to 2200.0, 'O' to 2300.0,
        'P' to 2400.0, 'Q' to 2500.0, 'R' to 2600.0, 'S' to 2700.0, 'T' to 2800.0,
        'U' to 2900.0, 'V' to 3000.0, 'W' to 3100.0, 'X' to 3200.0, 'Y' to 3300.0,
        'Z' to 3400.0,
        '0' to 3500.0, '1' to 3600.0, '2' to 3700.0, '3' to 3800.0, '4' to 3900.0,
        '5' to 4000.0, '6' to 4100.0, '7' to 4200.0, '8' to 4300.0, '9' to 4400.0
    )

    private val sampleRate = 44100
    private val detectedChars = mutableListOf<Char>()
    private var lastDetectionTime = System.currentTimeMillis()
    private val toleranceHz = 40.0 // Tolleranza ridotta per maggiore precisione
    private val confidenceThreshold = 0.7 // Soglia di confidenza

    // Buffer circolare per analisi temporale
    private val temporalBuffer = CircularBuffer(sampleRate / 4) // 250ms di buffer

    // Analizzatore di spettro migliorato
    private val spectrumAnalyzer = AdvancedSpectrumAnalyzer(sampleRate)

    fun processAudioBuffer(buffer: ShortArray, length: Int): String? {
        // Aggiungi campioni al buffer temporale
        temporalBuffer.addSamples(buffer, length)

        // Analizza solo se abbiamo abbastanza campioni
        if (temporalBuffer.isFull()) {
            val samples = temporalBuffer.getSamples()
            val detectedFreq = spectrumAnalyzer.detectDominantFrequency(samples)

            if (detectedFreq != null) {
                val matchResult = findBestMatch(detectedFreq)

                if (matchResult != null && matchResult.confidence > confidenceThreshold) {
                    val now = System.currentTimeMillis()

                    // Controllo timing migliorato
                    if (now - lastDetectionTime >= 200) { // 200ms tra rilevamenti
                        detectedChars.add(matchResult.char)
                        lastDetectionTime = now

                        // Verifica se abbiamo un ID completo
                        if (detectedChars.size == 5) {
                            val detectedId = detectedChars.joinToString("")
                            detectedChars.clear()
                            return detectedId
                        }
                    }
                } else {
                    // Reset se non troviamo match validi
                    if (System.currentTimeMillis() - lastDetectionTime > 1000) {
                        detectedChars.clear()
                    }
                }
            }
        }

        return null
    }

    private fun findBestMatch(frequency: Double): MatchResult? {
        var bestMatch: MatchResult? = null
        var bestScore = 0.0

        for ((char, targetFreq) in charToFreq) {
            val deviation = abs(frequency - targetFreq)

            if (deviation <= toleranceHz) {
                // Calcola confidenza basata sulla vicinanza alla frequenza target
                val confidence = 1.0 - (deviation / toleranceHz)

                if (confidence > bestScore) {
                    bestScore = confidence
                    bestMatch = MatchResult(char, confidence)
                }
            }
        }

        return bestMatch
    }

    private data class MatchResult(val char: Char, val confidence: Double)
}

class CircularBuffer(private val capacity: Int) {
    private val buffer = DoubleArray(capacity)
    private var writeIndex = 0
    private var size = 0

    fun addSamples(samples: ShortArray, length: Int) {
        for (i in 0 until length) {
            buffer[writeIndex] = samples[i].toDouble()
            writeIndex = (writeIndex + 1) % capacity
            if (size < capacity) size++
        }
    }

    fun getSamples(): DoubleArray {
        val result = DoubleArray(size)
        var readIndex = if (size == capacity) writeIndex else 0

        for (i in 0 until size) {
            result[i] = buffer[readIndex]
            readIndex = (readIndex + 1) % capacity
        }

        return result
    }

    fun isFull(): Boolean = size == capacity
}

class AdvancedSpectrumAnalyzer(private val sampleRate: Int) {

    fun detectDominantFrequency(samples: DoubleArray): Double? {
        if (samples.isEmpty()) return null

        val n = samples.size
        val fftSize = 1 shl (ceil(log2(n.toDouble())).toInt())

        // Applica finestra di Blackman per migliore risoluzione spettrale
        val windowed = DoubleArray(fftSize) { i ->
            if (i < n) {
                val blackman = 0.42 - 0.5 * cos(2 * PI * i / (n - 1)) + 0.08 * cos(4 * PI * i / (n - 1))
                samples[i] * blackman
            } else 0.0
        }

        val fftResult = performFFT(windowed)
        val magnitudes = fftResult.map { it.abs() }

        // Cerca nella banda di interesse (800-4500 Hz)
        val startBin = (800.0 * fftSize / sampleRate).toInt()
        val endBin = (4500.0 * fftSize / sampleRate).toInt().coerceAtMost(magnitudes.size - 1)

        // Trova picchi locali
        val peaks = findPeaks(magnitudes, startBin, endBin)

        // Restituisci il picco più prominente
        return peaks.maxByOrNull { it.magnitude }?.let { peak ->
            peak.bin * (sampleRate.toDouble() / fftSize)
        }
    }

    private fun findPeaks(magnitudes: List<Double>, startBin: Int, endBin: Int): List<Peak> {
        val peaks = mutableListOf<Peak>()
        val minPeakHeight = magnitudes.subList(startBin, endBin).maxOrNull()?.let { it * 0.3 } ?: 0.0

        for (i in (startBin + 1) until (endBin - 1)) {
            val current = magnitudes[i]
            val prev = magnitudes[i - 1]
            val next = magnitudes[i + 1]

            // Verifica se è un picco locale
            if (current > prev && current > next && current > minPeakHeight) {
                peaks.add(Peak(i, current))
            }
        }

        return peaks
    }

    private fun performFFT(input: DoubleArray): Array<Complex> {
        val n = input.size
        if (n == 1) return arrayOf(Complex(input[0], 0.0))

        val even = DoubleArray(n / 2) { input[2 * it] }
        val odd = DoubleArray(n / 2) { input[2 * it + 1] }

        val fftEven = performFFT(even)
        val fftOdd = performFFT(odd)

        return Array(n) { k ->
            if (k < n / 2) {
                val twiddle = Complex.polar(1.0, -2 * PI * k / n) * fftOdd[k]
                fftEven[k] + twiddle
            } else {
                val twiddle = Complex.polar(1.0, -2 * PI * (k - n / 2) / n) * fftOdd[k - n / 2]
                fftEven[k - n / 2] - twiddle
            }
        }
    }

    private data class Peak(val bin: Int, val magnitude: Double)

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