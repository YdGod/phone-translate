package com.screentranslator.app.voice

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Process

internal const val SPEECH_SAMPLE_RATE = 16_000

internal data class VoicePlaybackTarget(val packageName: String, val uid: Int, val label: String)

/** Resolve the package independently of any UI selection or projection result. */
@Suppress("DEPRECATION") // A declared sharedUserId cannot be isolated by Android's UID-based audio capture.
internal fun resolveVoicePlaybackTarget(context: Context, playbackPackage: String?, hasConsent: Boolean): VoicePlaybackTarget? {
    if (playbackPackage == null) return null // Full playback or microphone, determined by consent.
    check(hasConsent) { "请重新授权所选应用的播放声音。" }
    check(playbackPackage.isNotBlank()) { "请选择要听取声音的应用。" }
    check(playbackPackage != context.packageName) { "无法听取随屏翻自身的播放声音。" }
    val manager = context.packageManager
    val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(playbackPackage)
    val missing = "所选应用不可用，请重新选择。"
    check(manager.queryIntentActivities(launcher, 0).any { it.activityInfo?.packageName == playbackPackage }) { missing }
    val info = try { manager.getPackageInfo(playbackPackage, 0) }
        catch (_: PackageManager.NameNotFoundException) { error(missing) }
    val application = checkNotNull(info.applicationInfo) { missing }
    val uid = application.uid
    check(uid >= 0 && application.enabled) { missing }
    check(uid != Process.myUid()) { "无法听取随屏翻自身的播放声音。" }
    check(info.sharedUserId == null && manager.getPackagesForUid(uid)?.any { it != playbackPackage } != true) {
        "所选应用共享系统 UID，无法仅听取此应用的声音。"
    }
    return VoicePlaybackTarget(playbackPackage, uid, application.loadLabel(manager).toString().ifBlank { playbackPackage })
}

internal fun voicePlaybackConfiguration(projection: MediaProjection?, targetUid: Int?): AudioPlaybackCaptureConfiguration? {
    require(targetUid == null || (projection != null && targetUid >= 0 && targetUid != Process.myUid()))
    return projection?.let {
        AudioPlaybackCaptureConfiguration.Builder(it)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .apply {
                // Matching and excluding UIDs are mutually exclusive in Android's audio policy.
                if (targetUid == null) excludeUid(Process.myUid()) else addMatchingUid(targetUid)
            }
            .build()
    }
}

@SuppressLint("MissingPermission") // The setup activity and service both check RECORD_AUDIO.
internal fun openVoiceRecorder(projection: MediaProjection?, targetUid: Int?): AudioRecord {
    val playback = voicePlaybackConfiguration(projection, targetUid)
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
