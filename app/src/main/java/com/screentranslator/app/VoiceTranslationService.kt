package com.screentranslator.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
import com.screentranslator.app.data.AppSettings
import com.screentranslator.app.data.DeepSeekClient
import com.screentranslator.app.data.HunyuanModel
import com.screentranslator.app.data.LanguageCatalog
import com.screentranslator.app.data.OfflineTranslationClient
import com.screentranslator.app.data.SettingsRepository
import com.screentranslator.app.data.TranslationMode
import com.screentranslator.app.voice.SPEECH_SAMPLE_RATE
import com.screentranslator.app.voice.SpeechLanguage
import com.screentranslator.app.voice.SpeechModels
import com.screentranslator.app.voice.SpeechRecognizerSession
import com.screentranslator.app.voice.VoicePcmDownsampler
import com.screentranslator.app.voice.VoiceSoundWindow
import com.screentranslator.app.voice.VoiceSubtitleOverlay
import com.screentranslator.app.voice.VoiceSubtitleSilenceMillis
import com.screentranslator.app.voice.openVoiceRecorder
import com.screentranslator.app.voice.voiceSubtitlePages
import com.screentranslator.app.voice.voiceSubtitleReadingMillis
import java.io.File
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class VoiceTranslationService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val ai = DeepSeekClient()
    private val offline by lazy { OfflineTranslationClient(this) }
    private var worker: Job? = null
    private var recorder: AudioRecord? = null
    private var projection: MediaProjection? = null
    private var subtitles: VoiceSubtitleOverlay? = null
    private var lastTranslationNoticeAt: Long? = null
    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            if (projection != null) stopWithNotice("应用声音的分享已结束。")
        }
    }

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "语音翻译", NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
            },
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (worker != null) return START_NOT_STICKY
        if (intent?.action != ACTION_START) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            val language = checkNotNull(SpeechLanguage.fromCode(intent.getStringExtra(EXTRA_LANGUAGE))) { "请选择听取语言。" }
            check(Process.is64Bit()) { "语音翻译需要 64 位 Android 设备。" }
            check(Settings.canDrawOverlays(this)) { "请先允许悬浮窗，以显示语音字幕。" }
            check(checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                "请先允许录音权限。"
            }
            val models = SpeechModels(this)
            check(models.isInstalled(language)) { "请先下载${language.label}语音识别模型。" }
            val settings = SettingsRepository(this).load()
            val target = LanguageCatalog.tagFor(settings.targetLanguage)
            validateTranslation(language, target, settings)

            val consent = intent.getParcelableExtra(EXTRA_PROJECTION, Intent::class.java)
            val type = if (consent == null) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                else ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            val preparing = "正在加载${language.label}语音模型…"
            startForeground(NOTIFICATION_ID, notification(preparing), type)
            if (consent != null) {
                val media = getSystemService(MediaProjectionManager::class.java).getMediaProjection(Activity.RESULT_OK, consent)
                    ?: error("无法获取应用声音，请重新授权。")
                projection = media
                media.registerCallback(projectionCallback, Handler(Looper.getMainLooper()))
            }
            running = true
            publishStatus(preparing)
            worker = scope.launch {
                try {
                    runSession(language, target, settings, models.modelDirectory(language), projection)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: LinkageError) {
                    stopWithNotice("此设备无法加载语音识别引擎。")
                } catch (_: Exception) {
                    stopWithNotice("语音翻译未能继续，请检查音源和模型后重试。")
                }
            }
        } catch (error: Exception) {
            stopWithNotice(if (error is SecurityException) "无法开始录音，请重新授权后重试。"
                else error.message?.take(96) ?: "无法启动语音翻译。")
        }
        return START_NOT_STICKY
    }

    private fun validateTranslation(language: SpeechLanguage, target: String, settings: AppSettings) {
        if (target == language.code) return
        when (settings.translationMode) {
            TranslationMode.AI -> check(settings.apiKey.isNotBlank() && settings.model.isNotBlank()) {
                "请先在「服务」配置 AI 翻译的 API Key 和模型。"
            }
            TranslationMode.FIREFOX -> check(settings.translationMode.supportsTarget(target) &&
                (language == SpeechLanguage.EN || language == SpeechLanguage.JA)) {
                "轻量离线支持英语、日语译为中文。此语言组合请选择 AI 翻译或混元。"
            }
            TranslationMode.HUNYUAN -> {
                check(settings.translationMode.supportsTarget(target)) { "请选择混元支持的译文语言。" }
                check(HunyuanModel.supportedDevice && HunyuanModel(this).installed) { "请先在「服务」准备混元离线模型。" }
            }
        }
    }

    private suspend fun runSession(language: SpeechLanguage, target: String, settings: AppSettings,
                                   model: File, mediaProjection: MediaProjection?) = coroutineScope {
        val sound = VoiceSoundWindow()
        // Neither slow translation nor reading time should stop capture or create a growing backlog.
        val pending = Channel<VoiceLine>(4, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val translated = Channel<VoiceLine>(2, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        var recordingStartedAt: Long? = null
        var startupShownAt: Long? = null
        var visibleWindow: Long? = null
        var pageReadableUntil = 0L
        val silence = launch {
            while (true) {
                delay(CAPTION_CHECK_INTERVAL)
                val now = SystemClock.elapsedRealtime()
                val startedAt = recordingStartedAt
                if (startedAt != null && sound.shouldStopSession(now, startedAt)) {
                    stopWithNotice("连续 10 分钟未收到声音，已结束语音翻译。")
                    return@launch
                }
                val expired = visibleWindow?.let { it != sound.activeAt(now) } == true
                val startupExpired = startupShownAt?.let { now - it >= VoiceSubtitleSilenceMillis } == true
                if (expired || startupExpired) {
                    subtitles?.close()
                    startupShownAt = null
                    visibleWindow = null
                    pageReadableUntil = 0L
                }
            }
        }
        val presentation = launch {
            for (line in translated) {
                for (page in voiceSubtitlePages(line.text)) {
                    while (visibleWindow == line.window && sound.activeAt(SystemClock.elapsedRealtime()) == line.window) {
                        val remaining = pageReadableUntil - SystemClock.elapsedRealtime()
                        if (remaining <= 0) break
                        delay(minOf(remaining, CAPTION_CHECK_INTERVAL))
                    }
                    if (sound.activeAt(SystemClock.elapsedRealtime()) != line.window) break
                    subtitles?.show(page)
                    startupShownAt = null
                    visibleWindow = line.window
                    pageReadableUntil = SystemClock.elapsedRealtime() + voiceSubtitleReadingMillis(page)
                }
            }
        }
        val translation = launch {
            when {
                target == language.code -> translateLines(pending, translated, sound) { it }
                settings.translationMode == TranslationMode.AI -> translateLines(pending, translated, sound) {
                    ai.translate(settings, listOf(it)).single()
                }
                settings.translationMode == TranslationMode.FIREFOX -> {
                    val source = if (language == SpeechLanguage.JA) "japanese" else "english"
                    translateLines(pending, translated, sound) {
                        offline.translate(TranslationMode.FIREFOX, target, listOf(it), source) {}.single()
                    }
                }
                else -> offline.withHunyuanTranslator(target) { translate ->
                    translateLines(pending, translated, sound, translate)
                }
            }
        }
        try {
            withContext(Dispatchers.IO) {
                SpeechRecognizerSession.open(language, model).use { recognizer ->
                    currentCoroutineContext().ensureActive()
                    val audio = openVoiceRecorder(mediaProjection)
                    try {
                        withContext(Dispatchers.Main.immediate) {
                            recorder = audio
                            startRecording(audio, language)
                            val now = SystemClock.elapsedRealtime()
                            recordingStartedAt = now
                            startupShownAt = now
                        }
                        readAudio(audio, recognizer, language, pending, sound)
                    } finally {
                        withContext(NonCancellable + Dispatchers.Main.immediate) {
                            if (recorder === audio) recorder = null
                            runCatching { audio.stop() }
                            audio.release()
                        }
                    }
                }
            }
        } finally {
            pending.cancel()
            translated.cancel()
            translation.cancel()
            presentation.cancel()
            silence.cancel()
        }
    }

    @SuppressLint("MissingPermission") // Verified before launching the foreground service.
    private fun startRecording(audio: AudioRecord, language: SpeechLanguage) {
        audio.startRecording()
        check(audio.recordingState == AudioRecord.RECORDSTATE_RECORDING)
        val message = "正在听取${language.label}…"
        val overlay = VoiceSubtitleOverlay(this)
        overlay.show(message)
        subtitles = overlay
        // Keep the prior screen session until the new recognizer and its overlay are ready.
        stopService(Intent(this, TranslationService::class.java))
        if (!TranslationService.isRunning) BubbleService.show(this)
        listening = true
        publishStatus(message)
    }

    private suspend fun readAudio(audio: AudioRecord, recognizer: SpeechRecognizerSession, language: SpeechLanguage,
                                  pending: SendChannel<VoiceLine>, sound: VoiceSoundWindow) {
        val buffer = ShortArray(audio.sampleRate / 10)
        check(audio.sampleRate >= SPEECH_SAMPLE_RATE)
        val downsampler = if (audio.sampleRate > SPEECH_SAMPLE_RATE) VoicePcmDownsampler(audio.sampleRate) else null
        val samples = if (downsampler == null) buffer else ShortArray(SPEECH_SAMPLE_RATE / 10 + 1)
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = audio.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
            currentCoroutineContext().ensureActive()
            check(count >= 0)
            if (count == 0) {
                delay(20)
                continue
            }
            val length = downsampler?.convert(buffer, count, samples) ?: count
            if (length == 0) continue
            val now = SystemClock.elapsedRealtime()
            sound.observe(samples, length, now)
            val window = sound.activeAt(now)
            for (segment in recognizer.accept(samples, length)) {
                if (window != null && segment.isNotBlank()) {
                    pending.trySend(VoiceLine(prepareSpeechText(language, segment), window))
                }
            }
        }
    }

    private suspend fun translateLines(pending: ReceiveChannel<VoiceLine>, translated: SendChannel<VoiceLine>,
                                       sound: VoiceSoundWindow, translate: suspend (String) -> String) {
        for (source in pending) {
            if (sound.activeAt(SystemClock.elapsedRealtime()) != source.window) continue
            val text = try {
                translate(source.text).ifBlank { error("译文为空") }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                withContext(Dispatchers.Main.immediate) {
                    val now = SystemClock.elapsedRealtime()
                    if (sound.activeAt(now) == source.window && lastTranslationNoticeAt?.let { now - it >= 15_000 } != false) {
                        lastTranslationNoticeAt = now
                        Toast.makeText(this@VoiceTranslationService, "暂时无法翻译，已显示原文。", Toast.LENGTH_SHORT).show()
                    }
                }
                "原文 · ${source.text}"
            }
            if (sound.activeAt(SystemClock.elapsedRealtime()) == source.window) {
                translated.trySend(source.copy(text = text))
            }
        }
    }

    private data class VoiceLine(val text: String, val window: Long)

    private fun publishStatus(message: String) {
        statusText = message
        sendBroadcast(Intent(ACTION_STATUS_CHANGED).setPackage(packageName))
        if (running && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(message))
        }
    }

    private fun notification(message: String): Notification {
        val immutable = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val open = PendingIntent.getActivity(this, NOTIFICATION_ID, Intent(this, VoiceSetupActivity::class.java), immutable)
        val stop = PendingIntent.getService(this, NOTIFICATION_ID,
            Intent(this, VoiceTranslationService::class.java).setAction(ACTION_STOP), immutable)
        return Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_translate)
            .setContentTitle("随屏翻 · 语音翻译").setContentText(message).setContentIntent(open)
            .setCategory(Notification.CATEGORY_SERVICE).setOnlyAlertOnce(true).setOngoing(true)
            .addAction(Notification.Action.Builder(null, "结束语音翻译", stop).build()).build()
    }

    private fun stopWithNotice(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        stopSelf()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        subtitles?.onConfigurationChanged()
    }

    override fun onDestroy() {
        val wasRunning = running
        listening = false
        running = false
        scope.cancel()
        runCatching { recorder?.stop() } // Unblock the audio thread, which owns release().
        val media = projection
        projection = null
        media?.let {
            runCatching { it.unregisterCallback(projectionCallback) }
            runCatching { it.stop() }
        }
        offline.close()
        if (wasRunning && !TranslationService.isRunning && !MainActivity.isSettingsVisible) BubbleService.show(this)
        subtitles?.close()
        subtitles = null
        publishStatus("未开启")
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_STATUS_CHANGED = "com.screentranslator.app.VOICE_STATUS_CHANGED"
        private const val ACTION_START = "com.screentranslator.app.START_VOICE"
        private const val ACTION_STOP = "com.screentranslator.app.STOP_VOICE"
        private const val EXTRA_LANGUAGE = "voice_language"
        private const val EXTRA_PROJECTION = "voice_projection"
        private const val CHANNEL = "voice_translation"
        private const val NOTIFICATION_ID = 1003
        private const val CAPTION_CHECK_INTERVAL = 150L

        @Volatile var running = false
            private set
        @Volatile var listening = false
            private set
        @Volatile var statusText = "未开启"
            private set

        fun startIntent(context: Context, language: SpeechLanguage, projectionResult: Intent? = null): Intent =
            Intent(context, VoiceTranslationService::class.java).setAction(ACTION_START)
                .putExtra(EXTRA_LANGUAGE, language.code).putExtra(EXTRA_PROJECTION, projectionResult)
    }
}

internal fun prepareSpeechText(language: SpeechLanguage, text: String): String {
    val trimmed = text.trim()
    if (language != SpeechLanguage.EN || trimmed.none(Char::isUpperCase) || trimmed.any(Char::isLowerCase)) return trimmed
    val sentence = trimmed.lowercase(Locale.ROOT).replaceFirstChar { it.titlecase(Locale.ROOT) }
    return if (sentence.last() in ".?!") sentence else "$sentence."
}
