package com.screentranslator.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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
import com.screentranslator.app.data.OfflineTranslationClient
import com.screentranslator.app.data.SettingsRepository
import com.screentranslator.app.data.TranslationMode
import com.screentranslator.app.voice.LiveVoiceTranslation
import com.screentranslator.app.voice.SPEECH_SAMPLE_RATE
import com.screentranslator.app.voice.SpeechLanguage
import com.screentranslator.app.voice.SpeechModels
import com.screentranslator.app.voice.SpeechRecognizerSession
import com.screentranslator.app.voice.VoicePcmDownsampler
import com.screentranslator.app.voice.VoicePlaybackTarget
import com.screentranslator.app.voice.VoiceSoundWindow
import com.screentranslator.app.voice.VoiceSubtitleOverlay
import com.screentranslator.app.voice.VoiceSubtitleSilenceMillis
import com.screentranslator.app.voice.VoiceTranslationSettings
import com.screentranslator.app.voice.openVoiceRecorder
import com.screentranslator.app.voice.resolveVoicePlaybackTarget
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
    private lateinit var repository: SettingsRepository
    private var onSettingsChanged: (() -> Unit)? = null
    private val settingsChanges = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == SettingsRepository.ACTION_SETTINGS_CHANGED && !closed) onSettingsChanged?.invoke()
        }
    }
    private var worker: Job? = null
    private var recorder: AudioRecord? = null
    private var projection: MediaProjection? = null
    private var playbackTarget: VoicePlaybackTarget? = null
    private var subtitles: VoiceSubtitleOverlay? = null
    private var lastTranslationNoticeAt: Long? = null
    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            if (projection != null) stopWithNotice("应用声音的分享已结束。")
        }
    }

    override fun onCreate() {
        super.onCreate()
        repository = SettingsRepository(this)
        registerReceiver(settingsChanges, IntentFilter(SettingsRepository.ACTION_SETTINGS_CHANGED), Context.RECEIVER_NOT_EXPORTED)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "语音翻译", NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
            },
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            closeRecording()
            stopSelf()
            return START_NOT_STICKY
        }
        if (closed) { stopSelf(startId); return START_NOT_STICKY }
        if (worker != null) return START_NOT_STICKY
        if (intent?.action != ACTION_START) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            val language = checkNotNull(SpeechLanguage.fromCode(intent.getStringExtra(EXTRA_LANGUAGE))) { "请选择听取语言。" }
            val consent = intent.getParcelableExtra(EXTRA_PROJECTION, Intent::class.java)
            val requestedPackage = if (intent.hasExtra(EXTRA_PLAYBACK_PACKAGE)) {
                checkNotNull(intent.getStringExtra(EXTRA_PLAYBACK_PACKAGE)) { "请选择要听取声音的应用。" }
            } else null
            val selectedTarget = resolveVoicePlaybackTarget(this, requestedPackage, consent != null)
            playbackTarget = selectedTarget
            check(Process.is64Bit()) { "语音翻译需要 64 位 Android 设备。" }
            check(Settings.canDrawOverlays(this)) { "请先允许悬浮窗，以显示语音字幕。" }
            check(checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                "请先允许录音权限。"
            }
            val models = SpeechModels(this)
            check(models.isInstalled(language)) { "请先下载${language.label}语音识别模型。" }
            val settings = resolveTranslation(language, repository.load())
            settings.issue?.let { error(it) }

            val type = if (consent == null) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                else ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            val preparing = "正在加载${language.label}语音模型…" + targetStatusSuffix()
            startForeground(NOTIFICATION_ID, notification(preparing), type)
            translationSessionOwner.takeOver(this, ::stopForModeSwitch)
            if (consent != null) {
                val media = getSystemService(MediaProjectionManager::class.java).getMediaProjection(Activity.RESULT_OK, consent)
                    ?: error("无法获取应用声音，请重新授权。")
                projection = media
                media.registerCallback(projectionCallback, Handler(Looper.getMainLooper()))
            }
            // Freeze both the projection and target for this session; settings reloads only change translation.
            val sessionProjection = projection
            if (closed) return START_NOT_STICKY
            running = true
            publishStatus(preparing)
            worker = scope.launch {
                try {
                    runSession(language, settings, models.modelDirectory(language), sessionProjection, selectedTarget)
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

    private fun resolveTranslation(language: SpeechLanguage, settings: AppSettings): VoiceTranslationSettings =
        VoiceTranslationSettings.resolve(language, settings, ai::configurationIssue) {
            HunyuanModel.supportedDevice && HunyuanModel(this).installed
        }

    private suspend fun runSession(language: SpeechLanguage, initial: VoiceTranslationSettings,
                                   model: File, mediaProjection: MediaProjection?, target: VoicePlaybackTarget?) = coroutineScope {
        val sound = VoiceSoundWindow()
        // Neither slow translation nor reading time should stop capture or create a growing backlog.
        val pending = Channel<VoiceLine>(4, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        var recordingStartedAt: Long? = null
        var startupShownAt: Long? = null
        var visibleWindow: Long? = null
        var pageReadableUntil = 0L
        fun resetPresentation() {
            subtitles?.close()
            startupShownAt = null
            visibleWindow = null
            pageReadableUntil = 0L
        }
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
                if (expired || startupExpired) resetPresentation()
            }
        }
        val translation = LiveVoiceTranslation(this, ::resetPresentation) { config ->
            coroutineScope {
                // Isolate each settings version's queued pages; audio only feeds raw speech.
                val translated = Channel<VoiceLine>(2, onBufferOverflow = BufferOverflow.DROP_OLDEST)
                val presentation = launch {
                    for (line in translated) {
                        for (page in voiceSubtitlePages(line.text)) {
                            while (visibleWindow == line.window && sound.activeAt(SystemClock.elapsedRealtime()) == line.window) {
                                val remaining = pageReadableUntil - SystemClock.elapsedRealtime()
                                if (remaining <= 0) break
                                delay(minOf(remaining, CAPTION_CHECK_INTERVAL))
                            }
                            ensureActive()
                            if (sound.activeAt(SystemClock.elapsedRealtime()) != line.window) break
                            subtitles?.show(page)
                            startupShownAt = null
                            visibleWindow = line.window
                            pageReadableUntil = SystemClock.elapsedRealtime() + voiceSubtitleReadingMillis(page)
                        }
                    }
                }
                try {
                    translateSpeech(language, config, pending, translated, sound)
                } finally {
                    translated.cancel()
                    presentation.cancel()
                }
            }
        }
        translation.replace(initial)
        onSettingsChanged = {
            val updated = resolveTranslation(language, repository.load())
            if (translation.settings != updated) {
                val leavingFirefox = translation.settings?.translation?.translationMode == TranslationMode.FIREFOX &&
                    updated.translation?.translationMode != TranslationMode.FIREFOX
                translation.replace(updated)
                if (leavingFirefox) offline.close()
                lastTranslationNoticeAt = null
                if (listening) publishStatus(listeningMessage(language, updated))
            }
        }
        try {
            withContext(Dispatchers.IO) {
                SpeechRecognizerSession.open(language, model).use { recognizer ->
                    currentCoroutineContext().ensureActive()
                    // Model loading can take time. Do not record a stale/reassigned target UID.
                    if (target != null) {
                        check(resolveVoicePlaybackTarget(this@VoiceTranslationService, target.packageName, mediaProjection != null)?.uid == target.uid)
                    }
                    currentCoroutineContext().ensureActive()
                    val audio = openVoiceRecorder(mediaProjection, target?.uid)
                    try {
                        withContext(Dispatchers.Main.immediate) {
                            currentCoroutineContext().ensureActive()
                            check(!closed && projection === mediaProjection)
                            recorder = audio
                            startRecording(audio, language, checkNotNull(translation.settings))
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
            onSettingsChanged = null
            translation.cancel()
            pending.cancel()
            silence.cancel()
        }
    }

    @SuppressLint("MissingPermission") // Verified before launching the foreground service.
    private fun startRecording(audio: AudioRecord, language: SpeechLanguage, config: VoiceTranslationSettings) {
        audio.startRecording()
        check(audio.recordingState == AudioRecord.RECORDSTATE_RECORDING)
        val message = listeningMessage(language, config)
        val overlay = VoiceSubtitleOverlay(this)
        overlay.show(message)
        subtitles = overlay
        BubbleService.show(this)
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

    private fun targetStatusSuffix(): String = playbackTarget?.let { " · 仅听取 ${it.label}（${it.packageName}）" }.orEmpty()

    private fun listeningMessage(language: SpeechLanguage, config: VoiceTranslationSettings): String =
        ("正在听取${language.label}" + targetStatusSuffix() + (config.issue?.let { " · 仅显示原文：$it" } ?: "…"))

    private suspend fun translateSpeech(language: SpeechLanguage, config: VoiceTranslationSettings,
                                        pending: ReceiveChannel<VoiceLine>, translated: SendChannel<VoiceLine>,
                                        sound: VoiceSoundWindow) {
        val settings = config.translation
        when {
            settings == null -> translateLines(pending, translated, sound) { if (config.issue == null) it else "原文 · $it" }
            settings.translationMode == TranslationMode.AI -> translateLines(pending, translated, sound) {
                ai.translate(settings, listOf(it)).single()
            }
            settings.translationMode == TranslationMode.FIREFOX -> {
                val source = if (language == SpeechLanguage.JA) "japanese" else "english"
                translateLines(pending, translated, sound) {
                    offline.translate(TranslationMode.FIREFOX, config.target, listOf(it), source) {}.single()
                }
            }
            else -> {
                try {
                    offline.withHunyuanTranslator(config.target) { translate ->
                        translateLines(pending, translated, sound, translate)
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (listening) publishStatus(listeningMessage(language, config.copy(issue = "混元离线引擎未能加载。")))
                    translateLines(pending, translated, sound) { "原文 · $it" }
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
            currentCoroutineContext().ensureActive()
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
        if (closed) return
        // In particular, a revoked projection must cancel model startup/recorder handoff immediately.
        closeRecording()
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        stopSelf()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        subtitles?.onConfigurationChanged()
    }

    private var closed = false

    private fun stopForModeSwitch() {
        closeRecording()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun closeRecording() {
        if (closed) return
        closed = true
        listening = false
        running = false
        playbackTarget = null
        onSettingsChanged = null
        scope.cancel()
        runCatching { recorder?.stop() } // Unblock the audio thread, which owns release().
        val media = projection
        projection = null
        media?.let {
            runCatching { it.unregisterCallback(projectionCallback) }
            runCatching { it.stop() }
        }
        subtitles?.close()
        subtitles = null
        publishStatus("未开启")
    }

    override fun onDestroy() {
        val wasOwner = translationSessionOwner.release(this)
        closeRecording()
        offline.close()
        if (wasOwner && !MainActivity.isSettingsVisible) BubbleService.show(this)
        unregisterReceiver(settingsChanges)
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
        private const val EXTRA_PLAYBACK_PACKAGE = "voice_playback_package"
        private const val CHANNEL = "voice_translation"
        private const val NOTIFICATION_ID = 1003
        private const val CAPTION_CHECK_INTERVAL = 150L

        @Volatile var running = false
            private set
        @Volatile var listening = false
            private set
        @Volatile var statusText = "未开启"
            private set

        fun startIntent(context: Context, language: SpeechLanguage, projectionResult: Intent? = null,
                        playbackPackage: String? = null): Intent =
            Intent(context, VoiceTranslationService::class.java).setAction(ACTION_START)
                .putExtra(EXTRA_LANGUAGE, language.code).putExtra(EXTRA_PROJECTION, projectionResult).apply {
                    if (playbackPackage != null) putExtra(EXTRA_PLAYBACK_PACKAGE, playbackPackage)
                }
    }
}

internal fun prepareSpeechText(language: SpeechLanguage, text: String): String {
    val trimmed = text.trim()
    if (language != SpeechLanguage.EN || trimmed.none(Char::isUpperCase) || trimmed.any(Char::isLowerCase)) return trimmed
    val sentence = trimmed.lowercase(Locale.ROOT).replaceFirstChar { it.titlecase(Locale.ROOT) }
    return if (sentence.last() in ".?!") sentence else "$sentence."
}
