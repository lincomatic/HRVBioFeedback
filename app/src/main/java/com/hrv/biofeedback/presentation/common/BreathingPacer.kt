package com.hrv.biofeedback.presentation.common

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hrv.biofeedback.domain.model.BreathingPhase
import com.hrv.biofeedback.presentation.theme.ExhaleColor
import com.hrv.biofeedback.presentation.theme.InhaleColor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

@Composable
fun BreathingPacer(
    breathingRate: Double,
    modifier: Modifier = Modifier,
    inhaleRatio: Float = 0.4f,
    vibrationEnabled: Boolean = true,
    audioCuesEnabled: Boolean = false,
    audioVolume: Int = 50,
    onPhaseChange: ((BreathingPhase, Int) -> Unit)? = null
) {
    val context = LocalContext.current
    var phase by remember { mutableStateOf(BreathingPhase.INHALE) }
    var progress by remember { mutableFloatStateOf(0f) }
    var cycleCount by remember { mutableIntStateOf(0) }

    val vibrator = remember {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
        } catch (_: Exception) { null }
    }

    // Continuous audio tone generator
    val tonePlayer = remember(audioCuesEnabled) {
        if (audioCuesEnabled) BreathingTonePlayer(audioVolume) else null
    }

    DisposableEffect(audioCuesEnabled) {
        onDispose {
            tonePlayer?.stop()
            vibrator?.cancel()
        }
    }

    LaunchedEffect(breathingRate, inhaleRatio, audioCuesEnabled, audioVolume) {
        cycleCount = 0
        tonePlayer?.setVolume(audioVolume)

        val safeBreathingRate = breathingRate.coerceAtLeast(0.1)
        val safeInhaleRatio = inhaleRatio.coerceIn(0.05f, 0.95f)
        val cycleDurationMs = ((60_000.0 / safeBreathingRate)).toLong().coerceAtLeast(1L)
        val inhaleDurationMs = (cycleDurationMs * safeInhaleRatio).toLong().coerceAtLeast(1L)
        val exhaleDurationMs = (cycleDurationMs - inhaleDurationMs).coerceAtLeast(1L)
        val cycleStartNanos = System.nanoTime()
        var lastPhase: BreathingPhase? = null
        var lastCycleIndex = -1L

        while (true) {
            val elapsedNanos = System.nanoTime() - cycleStartNanos
            val elapsedMs = (elapsedNanos / 1_000_000L).coerceAtLeast(0L)
            val cycleIndex = elapsedMs / cycleDurationMs
            val cycleOffsetMs = elapsedMs - cycleIndex * cycleDurationMs

            cycleCount = cycleIndex.toInt()
            val newPhase = if (cycleOffsetMs < inhaleDurationMs) {
                BreathingPhase.INHALE
            } else {
                BreathingPhase.EXHALE
            }
            progress = if (newPhase == BreathingPhase.INHALE) {
                (cycleOffsetMs.toFloat() / inhaleDurationMs).coerceIn(0f, 1f)
            } else {
                ((cycleOffsetMs - inhaleDurationMs).toFloat() / exhaleDurationMs)
                    .coerceIn(0f, 1f)
            }

            if (newPhase != lastPhase || cycleIndex != lastCycleIndex) {
                phase = newPhase
                onPhaseChange?.invoke(newPhase, cycleCount)

                if (vibrationEnabled && vibrator != null) {
                    launch {
                        try {
                            vibrator.cancel()
                            if (vibrator.hasVibrator()) {
                                vibrator.vibrate(
                                    VibrationEffect.createOneShot(
                                        80,
                                        VibrationEffect.DEFAULT_AMPLITUDE
                                    )
                                )
                            }
                        } catch (t: Throwable) {
                            Log.w(
                                "BreathingPacer",
                                "Unable to vibrate at ${newPhase.name.lowercase()}",
                                t
                            )
                        }
                    }
                }

                tonePlayer?.stop()
                if (audioCuesEnabled && tonePlayer != null) {
                    launch(Dispatchers.Default) {
                        val remainingMs = if (newPhase == BreathingPhase.INHALE) {
                            inhaleDurationMs - cycleOffsetMs
                        } else {
                            exhaleDurationMs - (cycleOffsetMs - inhaleDurationMs)
                        }
                        if (newPhase == BreathingPhase.INHALE) {
                            tonePlayer.playRisingTone(remainingMs.coerceAtLeast(1L).toInt())
                        } else {
                            tonePlayer.playFallingTone(remainingMs.coerceAtLeast(1L).toInt())
                        }
                    }
                }

                lastPhase = newPhase
                lastCycleIndex = cycleIndex
            }

            delay(16)
        }
    }

    val phaseText = if (phase == BreathingPhase.INHALE) "Inhale" else "Exhale"

    Box(
        modifier = modifier.size(240.dp).aspectRatio(1f),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize().padding(8.dp)) {
            val radius = size.minDimension / 2f
            val centerX = size.width / 2f
            val centerY = size.height / 2f
            val left = centerX - radius
            val right = centerX + radius
            val top = centerY - radius
            val bottom = centerY + radius
            val circlePath = Path().apply {
                addOval(Rect(left, top, right, bottom))
            }

            val illuminatedPath = Path()
            val boundaryAngle = PI * (progress - 0.5f)
            val boundaryOffset = sin(boundaryAngle).toFloat()

            illuminatedPath.moveTo(left, top)

            val samples = 160
            for (i in 0..samples) {
                val u = -1f + (2f * i / samples)
                val halfWidth = radius * sqrt(1f - u * u)
                val boundaryX = centerX + halfWidth * boundaryOffset
                val y = centerY + radius * u

                if (i == 0) {
                    illuminatedPath.moveTo(left, y)
                } else {
                    illuminatedPath.lineTo(boundaryX, y)
                }
            }

            illuminatedPath.lineTo(left, bottom)
            illuminatedPath.close()

            if (phase == BreathingPhase.INHALE) {
                drawCircle(color = ExhaleColor, radius = radius)
                clipPath(circlePath) {
                    drawPath(illuminatedPath, InhaleColor)
                }
            } else {
                drawCircle(color = InhaleColor, radius = radius)
                clipPath(circlePath) {
                    drawPath(illuminatedPath, ExhaleColor)
                }
            }

            drawCircle(
                color = Color.White.copy(alpha = 0.35f),
                radius = radius,
                style = androidx.compose.ui.graphics.drawscope.Stroke(
                    width = 2.dp.toPx()
                )
            )
        }

        Text(
            text = phaseText,
            style = MaterialTheme.typography.titleMedium,
            color = Color.White,
            fontWeight = FontWeight.SemiBold,
            fontSize = 16.sp
        )
    }
}

/**
 * Generates continuous rising/falling tones for breathing guidance.
 * Uses a warm sine wave with harmonics for a relaxing sound.
 */
private class BreathingTonePlayer(private var volume: Int) {
    companion object {
        private const val SAMPLE_RATE = 22050
    }

    private var audioTrack: AudioTrack? = null
    private var generation = 0L

    fun setVolume(v: Int) { volume = v }

    fun playRisingTone(durationMs: Int) {
        // Frequency sweeps from 220 Hz to 440 Hz (A3 to A4) — gentle octave rise
        playToneSweep(220.0, 440.0, durationMs)
    }

    fun playFallingTone(durationMs: Int) {
        // Frequency sweeps from 440 Hz down to 220 Hz
        playToneSweep(440.0, 220.0, durationMs)
    }

    fun stop() {
        generation++
        stopTrack()
    }

    private fun stopTrack() {
        try {
            audioTrack?.stop()
            audioTrack?.release()
        } catch (_: Exception) {}
        audioTrack = null
    }

    private fun playToneSweep(startFreq: Double, endFreq: Double, durationMs: Int) {
        val currentGeneration = ++generation
        stopTrack()

        val numSamples = SAMPLE_RATE * durationMs / 1000
        if (numSamples <= 0) return

        val samples = ShortArray(numSamples)
        val amplitude = (volume / 100.0) * 0.25 * Short.MAX_VALUE

        var phaseAccum = 0.0
        for (i in 0 until numSamples) {
            val t = i.toDouble() / numSamples
            // Smooth frequency sweep (logarithmic for perceptual linearity)
            val freq = startFreq * Math.pow(endFreq / startFreq, t)

            // Fade envelope: smooth in/out to avoid clicks
            val envelope = when {
                t < 0.05 -> t / 0.05
                t > 0.95 -> (1.0 - t) / 0.05
                else -> 1.0
            }

            // Fundamental + soft 2nd harmonic for warmth
            val fundamental = sin(phaseAccum)
            val harmonic = 0.3 * sin(phaseAccum * 2.0)
            val sample = amplitude * envelope * (fundamental + harmonic) / 1.3

            samples[i] = sample.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()

            // Accumulate phase (prevents discontinuities in frequency sweep)
            phaseAccum += 2.0 * PI * freq / SAMPLE_RATE
        }

        if (generation != currentGeneration) return

        try {
            val bufferSize = samples.size * 2 // 16-bit = 2 bytes per sample
            audioTrack = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()

            audioTrack?.write(samples, 0, samples.size)
            audioTrack?.play()
        } catch (_: Exception) {
            stop()
        }
    }
}
