package com.screentranslator.app.voice

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Process

internal const val SPEECH_SAMPLE_RATE = 16_000

@SuppressLint("MissingPermission") // The setup activity and service both check RECORD_AUDIO.
internal fun openVoiceRecorder(projection: MediaProjection?): AudioRecord {
    val playback = projection?.let {
        AudioPlaybackCaptureConfiguration.Builder(it)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .excludeUid(Process.myUid())
            .build()
    }
    for (sampleRate in listOf(SPEECH_SAMPLE_RATE, 48_000, 44_100)) {
        val format = AudioFormat.Builder().setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()
        val minimum = AudioRecord.getMinBufferSize(sampleRate, format.channelMask, format.encoding)
        if (minimum <= 0) continue
        val builder = AudioRecord.Builder().setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(minimum, sampleRate))
        if (playback == null) builder.setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
        else builder.setAudioPlaybackCaptureConfig(playback)
        val recorder = try { builder.build() } catch (_: UnsupportedOperationException) { continue }
        if (recorder.state == AudioRecord.STATE_INITIALIZED) return recorder
        recorder.release()
    }
    error(if (playback == null) "无法启动麦克风，请检查录音权限。" else "无法采集应用声音，请重新授权后重试。")
}

/** Keeps the sample count and the unfinished averaging bucket across AudioRecord reads. */
internal class VoicePcmDownsampler(private val sourceRate: Int) {
    private var phase = 0
    private var sum = 0
    private var count = 0

    init { require(sourceRate > SPEECH_SAMPLE_RATE) }

    fun convert(input: ShortArray, length: Int, output: ShortArray): Int {
        var written = 0
        for (index in 0 until length) {
            sum += input[index]
            count++
            phase += SPEECH_SAMPLE_RATE
            if (phase >= sourceRate) {
                output[written++] = (sum / count).toShort()
                phase -= sourceRate
                sum = 0
                count = 0
            }
        }
        return written
    }
}
