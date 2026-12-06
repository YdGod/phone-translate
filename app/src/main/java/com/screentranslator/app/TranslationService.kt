package com.screentranslator.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.IBinder
import android.os.SystemClock
import android.util.Size
import android.widget.Toast
import com.screentranslator.app.capture.AccessibleCaptureSession
import com.screentranslator.app.capture.ProjectedAppBinding
import com.screentranslator.app.capture.ProjectedScreenSource
import com.screentranslator.app.core.FrameAnalysis
import com.screentranslator.app.core.NormalizedCaptureRegion
import com.screentranslator.app.core.OcrEngine
import com.screentranslator.app.core.RegionTextGate
import com.screentranslator.app.core.ScreenText
import com.screentranslator.app.core.MangaOcrRecognizer
import com.screentranslator.app.core.StabilityGate
import com.screentranslator.app.core.TranslationResultSummary
import com.screentranslator.app.core.RenderingSummary
import com.screentranslator.app.core.ProgressiveTranslation
import com.screentranslator.app.core.TranslationMemory
import com.screentranslator.app.core.offsetFromCrop
import com.screentranslator.app.data.AppSettings
import com.screentranslator.app.data.DeepSeekClient
import com.screentranslator.app.data.SettingsRepository
import com.screentranslator.app.data.LanguageCatalog
import com.screentranslator.app.data.OfflineTranslationClient
import com.screentranslator.app.data.TranslationMode
import com.screentranslator.app.data.captureRegionLabel
import com.screentranslator.app.overlay.OverlayController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

class TranslationService : Service(), OverlayController.Callbacks {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var repository: SettingsRepository
    private lateinit var overlays: OverlayController
    private val ocr by lazy { OcrEngine(mangaOcr = MangaOcrRecognizer(this)) }
    private val client = DeepSeekClient()
    private val offlineClient by lazy { OfflineTranslationClient(this) }
    private val gate = StabilityGate()
    private val regionText = RegionTextGate()
    private var cleanStableReady = false
    private var receivedFrames = 0
    private var cleanFrames = 0
    private var recognizedBlocks = 0
    private var translatedBlocks = 0
    private var unchangedBlocks = 0
    private var renderingSummary = RenderingSummary()
    private var lastStatusMessage = ""
    private var timingSummary = "尚未记录耗时"
    private var lastNotice = ""
    private var lastNoticeAt = 0L
    private var capture: AccessibleCaptureSession? = null
    private var appProjection: ProjectedScreenSource? = null
    private var request: Job? = null
    private var regionScan: Job? = null
    private var lastRegionFrame = 0
    private var manualTranslationRunning = false
    private var config = AppSettings()
    private var lastSettingsRead = 0L
    private var panelOpen = false
    private var targetVisible = true
    private var manualRequested = false
    private var manualAfterFrame = 0
    private var pausedForSettings = false
    private var destroyed = false
    private var restoreStandby = true
    private var lastBitmap: Bitmap? = null
    private var frameOcclusion: List<Rect> = emptyList()
    private var firstFrame = true
    private val cache = TranslationMemory()

    override fun onCreate() {
        super.onCreate()
        repository = SettingsRepository(this)
        config = repository.load()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "屏幕翻译", NotificationManager.IMPORTANCE_LOW).apply {
                description = "屏幕翻译运行状态和停止入口"
                setShowBadge(false)
            }
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopSelf()
            ACTION_EXIT -> { restoreStandby = false; stopSelf() }
            ACTION_START, ACTION_START_APP -> {
                if (intent.action == ACTION_START && capture != null && appProjection == null) return START_NOT_STICKY
                try {
                    val projectionData = if (intent.action == ACTION_START_APP) {
                        intent.getParcelableExtra(EXTRA_APP_CAPTURE_RESULT, Intent::class.java)
                            ?: error("请在系统选择器中重新选择要翻译的应用")
                    } else null
                    startCapture(projectionData, intent.getStringExtra(EXTRA_APP_PICKER_PACKAGE))
                } catch (e: Exception) { failAndStop(e.message ?: "无法启动屏幕捕获") }
            }
            else -> if (!isRunning) stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startCapture(projectionData: Intent?, pickerPackage: String? = null) {
        val access = ScreenAccessService.instance ?: error("请在系统无障碍设置中开启随屏翻服务")
        val settings = repository.load()
        if (settings.requiresApiCredentials && (settings.apiKey.isBlank() || settings.model.isBlank())) {
            error("请先配置 API Key 和模型")
        }
        val alreadyRunning = isRunning
        val type = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
            (if (projectionData == null) 0 else ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        startForeground(NOTIFICATION_ID, notification("正在启动屏幕翻译"), type)

        capture?.close()
        capture = null
        appProjection?.close()
        appProjection = null
        if (!::overlays.isInitialized) {
            overlays = OverlayController(access, this)
            BubbleService.hide(this)
            overlays.attach()
        }
        invalidatePage(dropFrame = true)
        cache.clear()
        if (projectionData == null) repository.captureAppPackage = null
        config = settings.copy(captureAppPackage = repository.captureAppPackage)
        targetVisible = projectionData == null
        manualRequested = projectionData != null && !config.autoTranslate
        manualAfterFrame = cleanFrames

        val binding = projectionData?.let {
            val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                .resolveActivity(packageManager)?.packageName
            ProjectedAppBinding(setOfNotNull(packageName, pickerPackage, launcher, "com.android.systemui", "android"))
        }
        val projected = projectionData?.let { startAppProjection(it) }
        capture = AccessibleCaptureSession(access, ::onFrame,
            { invalidatePage(dropFrame = true) },
            { message -> invalidatePage(dropFrame = true); setStatus(message) },
            { failAndStop("随屏翻无障碍服务已断开，请重新开启") },
            shouldInvalidateOnTargetScroll = { NormalizedCaptureRegion.decode(config.region) == null },
            onOcclusionChanged = overlays::setCaptureOcclusion,
            onFrameOcclusion = { frameOcclusion = it },
            selectedApp = { binding?.let { it.packageName.orEmpty() } },
            mayCaptureDisplay = { !panelOpen && !destroyed && !MainActivity.isSettingsVisible },
            hideForDisplayCapture = overlays::setDisplayCaptureHidden,
            captureProjected = projected?.let { it::capture },
            observeForegroundApp = { owner ->
                binding?.observe(owner.takeIf { targetVisible }, SystemClock.uptimeMillis())?.let { selected ->
                    repository.captureAppPackage = selected
                    config = config.copy(captureAppPackage = selected)
                    setStatus("应用模式已开启 · 正在读取所选应用")
                }
            })
        isRunning = true
        capture!!.start()
        stopService(Intent(this, VoiceTranslationService::class.java))
        setStatus(if (binding == null) "请打开要翻译的应用" else "正在打开系统选择的应用")
        if (binding != null) scope.launch {
            kotlinx.coroutines.delay(5_000)
            if (appProjection === projected && binding.packageName == null) {
                failAndStop("系统未打开要翻译的应用，请重新选择「单个应用」。")
            }
        }
        if (!alreadyRunning) scope.launch {
            while (true) {
                kotlinx.coroutines.delay(180)
                tick()
            }
        }
    }

    private fun startAppProjection(data: Intent): ProjectedScreenSource {
        lateinit var projection: ProjectedScreenSource
        projection = ProjectedScreenSource(this, data,
            onVisibilityChanged = { visible ->
                if (appProjection === projection && targetVisible != visible) {
                    targetVisible = visible
                    invalidatePage(dropFrame = true)
                    if (!visible) setStatus("应用模式已暂停 · 返回所选应用后继续")
                }
            },
            onStopped = {
                if (appProjection === projection) {
                    if (VoiceTranslationService.running) stopSelf()
                    else failAndStop("应用共享已结束，已停止屏幕翻译。")
                }
            })
        appProjection = projection
        projection.start()
        return projection
    }

    private fun onFrame(bitmap: Bitmap) {
        if (destroyed || !isRunning) { bitmap.recycle(); return }
        receivedFrames++
        updateDiagnostics()
        if (pauseForSettings()) { bitmap.recycle(); return }
        if (!targetVisible) {
            bitmap.recycle(); return
        }
        cleanFrames++
        lastBitmap?.recycle()
        lastBitmap = bitmap
        if (!config.autoTranslate || NormalizedCaptureRegion.decode(config.region) == null) {
            val frameAt = SystemClock.elapsedRealtime()
            if (gate.observe(FrameAnalysis.sample(bitmap, config.region, frameOcclusion), frameAt)) {
                request?.cancel(); request = null
                overlays.clear()
                if (!firstFrame && targetVisible && !panelOpen) setStatus(if (config.autoTranslate) "画面变化，等待停止" else "手动模式 · 点小球翻译")
            }
            cleanStableReady = gate.ready(frameAt, config.stableDelayMs)
        }
        firstFrame = false
        updateDiagnostics()
        tick()
    }

    private fun tick() {
        if (destroyed || !isRunning || panelOpen || !targetVisible) return
        if (pauseForSettings()) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastSettingsRead > 1000) {
            lastSettingsRead = now
            val updated = repository.load()
            if (updated != config) {
                if (updated.translationMode != config.translationMode) offlineClient.close()
                val captureChanged = updated.region != config.region || updated.captureAppPackage != config.captureAppPackage
                config = updated
                cache.clear()
                invalidatePage(dropFrame = captureChanged)
                setStatus(if (config.autoTranslate) "自动翻译已开启" else "手动模式 · 点小球翻译")
            }
        }
        val bitmap = lastBitmap ?: return
        val selectedRegion = NormalizedCaptureRegion.decode(config.region)
        if (config.autoTranslate && selectedRegion != null && !manualRequested) {
            if (!manualTranslationRunning || request?.isActive != true) scanRegion(bitmap, selectedRegion)
            return
        }
        if (request?.isActive == true) return
        // Stability requires two actual clean frames. Re-reading an old bitmap is not proof.
        val shouldRun = (manualRequested && cleanFrames > manualAfterFrame) ||
            (config.autoTranslate && cleanStableReady && gate.ready(now, config.stableDelayMs))
        if (!shouldRun) return
        val manual = manualRequested
        manualRequested = false
        gate.markSubmitted()
        val settings = config
        val snapshot = bitmap.copy(Bitmap.Config.ARGB_8888, false)
        manualTranslationRunning = manual
        launchTranslation(settings, selectedRegion, Size(snapshot.width, snapshot.height),
            recognize = { emit -> ocr.recognizeProgressively(snapshot, settings.region, settings.ocrScript, emit) },
            release = { snapshot.recycle() }, recordRegionText = manual && settings.autoTranslate && selectedRegion != null)
    }

    private fun scanRegion(bitmap: Bitmap, region: NormalizedCaptureRegion) {
        if (cleanFrames <= lastRegionFrame || regionScan?.isCompleted == false) return
        lastRegionFrame = cleanFrames
        val settings = config
        val frameSize = Size(bitmap.width, bitmap.height)
        val bounds = region.bounds(frameSize.width, frameSize.height)
        regionScan = scope.launch {
            try {
                val started = SystemClock.elapsedRealtime()
                val cropped = Bitmap.createBitmap(bitmap, bounds.left, bounds.top, bounds.width(), bounds.height())
                val snapshot = if (cropped === bitmap) bitmap.copy(Bitmap.Config.ARGB_8888, false) else cropped
                val blocks = try {
                    ocr.recognizeRegionFrame(snapshot, frameSize.width, frameSize.height, settings.ocrScript)
                        .map { it.offsetFromCrop(bounds.left, bounds.top) }
                } finally {
                    snapshot.recycle()
                }
                ensureActive()
                if (config != settings || panelOpen || !targetVisible || destroyed) return@launch
                val ocrMs = SystemClock.elapsedRealtime() - started
                when (regionText.observe(blocks.map { it.text })) {
                    RegionTextGate.Change.SAME -> {
                        if (request?.isCompleted != false) {
                            overlays.updateBlackPanelPositions(blocks, frameSize.width, frameSize.height, region)
                        }
                    }
                    RegionTextGate.Change.CLEARED -> {
                        replaceRegionText()
                        recognizedBlocks = 0
                        translatedBlocks = 0
                        unchangedBlocks = 0
                        setStatus("等待选区出现文字")
                    }
                    RegionTextGate.Change.CHANGED -> {
                        replaceRegionText()
                        launchTranslation(settings, region, frameSize, recognize = { blocks }, priorOcrMs = ocrMs)
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (!destroyed && request?.isActive != true) {
                    setStatus(error.message?.take(130) ?: "无法识别选区文字")
                }
            }
        }
    }

    private fun replaceRegionText() {
        request?.cancel()
        request = null
        gate.reset()
        overlays.clear()
    }

    private fun launchTranslation(
        settings: AppSettings,
        region: NormalizedCaptureRegion?,
        frameSize: Size,
        recognize: suspend (suspend (List<ScreenText>) -> Unit) -> List<ScreenText>,
        release: () -> Unit = {},
        priorOcrMs: Long? = null,
        recordRegionText: Boolean = false,
    ) {
        val generation = gate.generation
        request = scope.launch {
            try {
                if (settings.requiresApiCredentials && (settings.apiKey.isBlank() || settings.model.isBlank())) {
                    setStatus("请在设置中填写 API Key 并选择模型")
                    return@launch
                }
                setStatus(if (priorOcrMs == null) "正在识别文字…" else "正在翻译选区文字…")
                recognizedBlocks = 0
                translatedBlocks = 0
                unchangedBlocks = 0
                timingSummary = "正在处理当前画面"
                updateDiagnostics()
                var shown = emptyList<ScreenText>()
                val result = ProgressiveTranslation(cache).run(
                    recognize = recognize,
                    translate = { texts, emit ->
                        when (settings.translationMode) {
                            TranslationMode.AI -> client.translateIncrementally(settings, texts, emit)
                            TranslationMode.FIREFOX, TranslationMode.HUNYUAN ->
                                offlineClient.translate(settings.translationMode, LanguageCatalog.tagFor(settings.targetLanguage),
                                    texts, settings.ocrScript, emit)
                        }
                    },
                ) { progress ->
                    ensureActive()
                    if (gate.generation != generation || config != settings || !targetVisible || destroyed) {
                        throw CancellationException("Page is no longer current")
                    }
                    val translated = progress.blocks.map { it.copy(targetLanguageTag = LanguageCatalog.tagFor(settings.targetLanguage)) }
                    // Do not rebuild the overlay for empty/no-change supplementary passes.
                    // Replacements contain only the current OCR selection, so late replies
                    // to retired guesses never cover a corrected paragraph.
                    if (translated != shown) {
                        overlays.show(translated, frameSize.width, frameSize.height, region)
                        shown = translated
                    }
                    val summary = TranslationResultSummary.from(translated)
                    recognizedBlocks = summary.recognized
                    translatedBlocks = summary.changed
                    unchangedBlocks = summary.unchanged
                    val order = ocr.lastScriptOrder.joinToString("→") { script ->
                        when (script) { "latin" -> "拉丁"; "chinese" -> "中文"; "japanese" -> "日文"; else -> "韩文" }
                    }
                    val prior = priorOcrMs ?: 0
                    timingSummary = "识别顺序 $order\n首批结果 ${progress.firstResultMs?.let { "${it + prior}ms" } ?: "等待中"} · " +
                        "识别 ${(priorOcrMs ?: progress.ocrMs)?.let { "${it}ms" } ?: "进行中"} · " +
                        "${settings.translationMode.label}耗时累计 ${progress.requestWaitMs}ms · 整页 ${progress.elapsedMs + prior}ms"
                    updateDiagnostics()
                    if (progress.complete) setStatus(summary.status())
                    else if (summary.changed + summary.unchanged > 0) {
                        setStatus("已处理 ${summary.changed + summary.unchanged}/${summary.recognized} 个区域 · " +
                            if (progress.ocrComplete) "正在翻译剩余文字…" else "正在补查文字…")
                    } else if (summary.recognized > 0) setStatus("正在翻译 ${summary.recognized} 个文字区域…")
                }
                if (recordRegionText) regionText.observe(result.blocks.map { it.text })
                if (result.blocks.isEmpty()) {
                    setStatus("未识别到文字 · 请查看清晰文字页面或调整范围")
                    notice("已读取窗口，但未找到可识别的文字。请检查原文语言和翻译范围。")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (gate.generation == generation) {
                    setStatus(e.message?.take(130) ?: "翻译失败，请重试")
                    notice("翻译失败：${e.message?.take(120) ?: "请检查接口配置和网络"}")
                    // Do not automatically repeat paid or invalid requests on an unchanged page.
                    // Manual action or a new page can retry.
                }
            } finally {
                if (gate.generation == generation) manualTranslationRunning = false
                release()
            }
        }
    }

    private fun pauseForSettings(): Boolean {
        if (MainActivity.isSettingsVisible) {
            if (!pausedForSettings) {
                pausedForSettings = true
                invalidatePage(dropFrame = true)
                setStatus("设置界面暂停识别 · 请返回目标应用")
            }
            return true
        }
        if (pausedForSettings) {
            pausedForSettings = false
            lastSettingsRead = 0L
            gate.reset()
        }
        return false
    }

    private fun invalidatePage(dropFrame: Boolean = false) {
        request?.cancel(); request = null
        regionScan?.cancel()
        lastRegionFrame = cleanFrames
        regionText.reset()
        manualTranslationRunning = false
        gate.reset()
        cleanStableReady = false
        if (dropFrame) { lastBitmap?.recycle(); lastBitmap = null }
        if (::overlays.isInitialized) overlays.clear()
    }

    override fun translateOnce() {
        if (::overlays.isInitialized) overlays.showTranslation()
        request?.cancel(); request = null
        regionScan?.cancel()
        lastRegionFrame = cleanFrames
        regionText.reset()
        gate.reset()
        manualRequested = true
        manualAfterFrame = cleanFrames
        tick()
    }

    override fun toggleAuto() {
        val enabled = !config.autoTranslate
        repository.setAutoTranslate(enabled)
        config = config.copy(autoTranslate = enabled)
        invalidatePage()
        setStatus(if (enabled) "自动翻译已开启" else "自动翻译已暂停 · 可手动翻译")
    }

    override fun onRegionSelected(region: NormalizedCaptureRegion?) {
        if (destroyed) return
        val mode = region?.encode() ?: "full"
        repository.captureRegion = mode
        config = config.copy(region = mode)
        invalidatePage(dropFrame = true)
        manualRequested = region != null && !config.autoTranslate
        manualAfterFrame = cleanFrames
        val state = when {
            config.autoTranslate && region != null -> "跟随选区文字"
            config.autoTranslate -> "等待画面稳定"
            manualRequested -> "准备翻译所选区域"
            else -> "可手动翻译"
        }
        if (region != null) overlays.showTranslation()
        setStatus("已切换为${captureRegionLabel(mode)} · $state")
    }

    override fun onCaptureAppSelected(packageName: String?) {
        if (destroyed || packageName != null) return
        runCatching { startCapture(null) }.onFailure { failAndStop("无法切换到全屏模式，请重新开启翻译。") }
    }

    override fun openAppCapturePicker() {
        startActivity(Intent(this, MainActivity::class.java).setAction(MainActivity.ACTION_REQUEST_APP_CAPTURE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
    }

    override fun openSettings() {
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
    }

    override fun stop() { stopSelf() }

    override fun onOutsideTouch() {
        if (destroyed || panelOpen || MainActivity.isSettingsVisible) return
        // A custom area already detects its own changes without reacting to unrelated touches.
        if (NormalizedCaptureRegion.decode(config.region) != null) return
        // Only the initial outside DOWN is delivered; subsequent clean frames decide stability.
        invalidatePage()
        setStatus(if (config.autoTranslate) "画面操作中，停止后自动翻译" else "手动模式 · 点小球翻译")
    }

    override fun onPanelChanged(open: Boolean) {
        panelOpen = open
        if (open) {
            cleanStableReady = false
            regionScan?.cancel()
            lastRegionFrame = cleanFrames
        }
        // The menu pauses new requests. The current clean frame can finish in the transcript.
    }

    private fun setStatus(message: String) {
        if (destroyed) return
        lastStatusMessage = message
        statusText = message + renderingSummary.statusSuffix
        overlays.setStatus(message, config.autoTranslate)
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(statusText))
        }
    }

    private fun notice(message: String) {
        val now = SystemClock.elapsedRealtime()
        if (message != lastNotice || now - lastNoticeAt > 15000) {
            lastNotice = message; lastNoticeAt = now
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
    }

    private fun updateDiagnostics() {
        val regionName = captureRegionLabel(config.region)
        val frameSize = lastBitmap?.takeUnless { it.isRecycled }?.let { "${it.width}×${it.height}" } ?: "暂无"
        diagnosticSummary = "接收画面 $receivedFrames · 有效采样 $cleanFrames · 最近识别 $recognizedBlocks 区域 · 译文有变化 $translatedBlocks 区域 · 原样保留 $unchangedBlocks 区域\n" +
            "原文语言 ${LanguageCatalog.sourceScripts.getValue(config.ocrScript)} · 识别范围 $regionName · 最近截图 $frameSize\n" +
            "画面显示 ${renderingSummary.displayed} · 适配显示 ${renderingSummary.adapted} · 黑框空间不足 ${renderingSummary.panelNotPlaced} · 坐标无效 ${renderingSummary.invalidGeometry} · 等待译文 ${renderingSummary.noTranslation}\n" +
            "$timingSummary\n${ocr.lastEnhancementSummary}"
    }

    override fun onRenderingSummary(summary: RenderingSummary) {
        if (destroyed) return
        renderingSummary = summary
        statusText = lastStatusMessage + summary.statusSuffix
        updateDiagnostics()
    }

    private fun notification(message: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, TranslationService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_translate).setContentTitle("随屏翻正在运行")
            .setContentText(message).setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, "结束翻译", stop).build())
            .setCategory(Notification.CATEGORY_SERVICE).build()
    }

    private fun failAndStop(message: String) {
        Toast.makeText(this, message.take(160), Toast.LENGTH_LONG).show()
        stopSelf()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!::overlays.isInitialized) return
        invalidatePage(dropFrame = true)
        overlays.onConfigurationChanged()
    }

    override fun onDestroy() {
        destroyed = true
        isRunning = false
        statusText = "未开启"
        capture?.close(); capture = null
        appProjection?.close(); appProjection = null
        request?.cancel()
        regionScan?.cancel()
        scope.cancel()
        offlineClient.close()
        lastBitmap?.recycle(); lastBitmap = null
        cache.clear()
        if ((restoreStandby || VoiceTranslationService.running) && !MainActivity.isSettingsVisible) {
            BubbleService.show(this)
        }
        if (::overlays.isInitialized) overlays.detach()
        // Wait for any non-cancellable ML Kit operation before closing its recognizer.
        CoroutineScope(Dispatchers.Main).launch { ocr.close() }
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_START = "com.screentranslator.app.START"
        const val ACTION_START_APP = "com.screentranslator.app.START_APP_CAPTURE"
        const val EXTRA_APP_CAPTURE_RESULT = "app_capture_result"
        const val EXTRA_APP_PICKER_PACKAGE = "app_capture_picker_package"
        const val ACTION_STOP = "com.screentranslator.app.STOP"
        const val ACTION_EXIT = "com.screentranslator.app.EXIT"
        private const val CHANNEL = "screen_translation"
        private const val NOTIFICATION_ID = 1001
        @Volatile var isRunning: Boolean = false
            private set
        @Volatile var statusText: String = "未开启"
            private set
        @Volatile var diagnosticSummary: String = "尚未接收画面"
            private set
    }
}
