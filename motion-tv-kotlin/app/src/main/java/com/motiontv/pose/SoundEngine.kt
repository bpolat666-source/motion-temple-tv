package com.motiontv.pose

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random

class SoundEngine {
    private val sampleRate = 22050

    private var coinTrack: AudioTrack? = null
    private var jumpTrack: AudioTrack? = null
    private var slideTrack: AudioTrack? = null
    private var laneTrack: AudioTrack? = null
    private var crashTrack: AudioTrack? = null
    private var startTrack: AudioTrack? = null
    private var musicTrack: AudioTrack? = null

    init {
        try {
            coinTrack = buildStaticTrack(genToneSweep(0.14f, 1174f, 1760f, 0.35f))
            jumpTrack = buildStaticTrack(genToneSweep(0.18f, 220f, 640f, 0.38f))
            slideTrack = buildStaticTrack(genNoiseSweep(0.20f, 420f, 130f, 0.35f))
            laneTrack = buildStaticTrack(genToneSweep(0.06f, 360f, 500f, 0.22f))
            crashTrack = buildStaticTrack(genCrash(0.35f))
            startTrack = buildStaticTrack(genFanfare())
            musicTrack = buildMusicLoop()
        } catch (_: Exception) {
        }
    }

    private fun buildStaticTrack(samples: ShortArray): AudioTrack? {
        return try {
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_GAME)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(samples.size * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
            track.write(samples, 0, samples.size)
            track
        } catch (_: Exception) {
            null
        }
    }

    private fun buildMusicLoop(): AudioTrack? {
        // 3.2 saniyelik tempolu tapinak kosu ritmi (150 BPM, 8 vurus)
        val totalSamples = (sampleRate * 3.2f).toInt()
        val samples = ShortArray(totalSamples)
        val beatLen = totalSamples / 8
        val bassNotes = floatArrayOf(110f, 110f, 130.8f, 146.8f, 110f, 110f, 164.8f, 146.8f)

        for (i in 0 until totalSamples) {
            val beatIdx = (i / beatLen).coerceIn(0, 7)
            val localT = (i % beatLen).toFloat() / sampleRate
            val t = i.toFloat() / sampleRate

            val drumEnv = exp(-localT * 18.0).toFloat()
            val drumFreq = if (beatIdx % 2 == 0) 95f - localT * 120f else 155f - localT * 140f
            val drum = sin(2.0 * PI * drumFreq.coerceAtLeast(45f) * localT).toFloat() * drumEnv * 0.28f

            val bassEnv = exp(-localT * 5.0).toFloat()
            val bassFreq = bassNotes[beatIdx]
            val bass = (sin(2.0 * PI * bassFreq * t) + 0.35 * sin(4.0 * PI * bassFreq * t)).toFloat() * bassEnv * 0.16f

            val halfBeat = ((i % (beatLen / 2)).toFloat() / sampleRate)
            val hatEnv = exp(-halfBeat * 45.0).toFloat()
            val hat = (Random.nextFloat() * 2f - 1f) * hatEnv * 0.05f

            val mixed = (drum + bass + hat).coerceIn(-0.85f, 0.85f)
            samples[i] = (mixed * Short.MAX_VALUE).toInt().toShort()
        }

        val track = buildStaticTrack(samples)
        try {
            track?.setLoopPoints(0, samples.size, -1)
        } catch (_: Exception) {
        }
        return track
    }

    private fun genToneSweep(durationSec: Float, startHz: Float, endHz: Float, vol: Float): ShortArray {
        val count = (sampleRate * durationSec).toInt()
        val out = ShortArray(count)
        var phase = 0.0
        for (i in 0 until count) {
            val p = i.toFloat() / count
            val freq = startHz + (endHz - startHz) * p
            phase += 2.0 * PI * freq / sampleRate
            val env = (1f - p) * vol
            out[i] = (sin(phase) * env * Short.MAX_VALUE).toInt().toShort()
        }
        return out
    }

    private fun genNoiseSweep(durationSec: Float, startHz: Float, endHz: Float, vol: Float): ShortArray {
        val count = (sampleRate * durationSec).toInt()
        val out = ShortArray(count)
        var phase = 0.0
        for (i in 0 until count) {
            val p = i.toFloat() / count
            val freq = startHz + (endHz - startHz) * p
            phase += 2.0 * PI * freq / sampleRate
            val env = (1f - p) * vol
            val wave = (sin(phase).toFloat() * 0.6f + (Random.nextFloat() * 2f - 1f) * 0.4f)
            out[i] = (wave * env * Short.MAX_VALUE).toInt().toShort()
        }
        return out
    }

    private fun genCrash(durationSec: Float): ShortArray {
        val count = (sampleRate * durationSec).toInt()
        val out = ShortArray(count)
        for (i in 0 until count) {
            val p = i.toFloat() / count
            val env = exp(-p * 6.0).toFloat() * 0.55f
            val low = sin(2.0 * PI * (100.0 - 50.0 * p) * i / sampleRate).toFloat()
            val noise = Random.nextFloat() * 2f - 1f
            out[i] = ((low * 0.55f + noise * 0.45f) * env * Short.MAX_VALUE).toInt().toShort()
        }
        return out
    }

    private fun genFanfare(): ShortArray {
        val notes = floatArrayOf(523.25f, 659.25f, 783.99f, 1046.5f)
        val noteLen = (sampleRate * 0.09f).toInt()
        val out = ShortArray(noteLen * notes.size)
        for (n in notes.indices) {
            for (i in 0 until noteLen) {
                val p = i.toFloat() / noteLen
                val env = (1f - p * 0.6f) * 0.35f
                val v = sin(2.0 * PI * notes[n] * i / sampleRate).toFloat() * env
                out[n * noteLen + i] = (v * Short.MAX_VALUE).toInt().toShort()
            }
        }
        return out
    }

    private fun trigger(track: AudioTrack?) {
        if (track == null) return
        try {
            if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                track.stop()
            }
            track.reloadStaticData()
            track.play()
        } catch (_: Exception) {
        }
    }

    fun playCoin() = trigger(coinTrack)
    fun playJump() = trigger(jumpTrack)
    fun playSlide() = trigger(slideTrack)
    fun playLane() = trigger(laneTrack)
    fun playCrash() = trigger(crashTrack)
    fun playStart() = trigger(startTrack)

    fun startMusic() {
        try {
            if (musicTrack?.playState != AudioTrack.PLAYSTATE_PLAYING) {
                musicTrack?.play()
            }
        } catch (_: Exception) {
        }
    }

    fun stopMusic() {
        try {
            if (musicTrack?.playState == AudioTrack.PLAYSTATE_PLAYING) {
                musicTrack?.pause()
            }
        } catch (_: Exception) {
        }
    }

    fun release() {
        listOf(coinTrack, jumpTrack, slideTrack, laneTrack, crashTrack, startTrack, musicTrack).forEach {
            try {
                it?.stop()
                it?.release()
            } catch (_: Exception) {
            }
        }
    }
}
