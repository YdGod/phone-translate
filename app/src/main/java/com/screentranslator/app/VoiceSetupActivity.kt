package com.screentranslator.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.provider.Settings
import android.text.format.Formatter
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import com.screentranslator.app.data.AppSettings
import com.screentranslator.app.data.HunyuanModel
import com.screentranslator.app.data.LanguageCatalog
import com.screentranslator.app.data.SettingsRepository
import com.screentranslator.app.data.TranslationMode
import com.screentranslator.app.ui.AppAppearance
import com.screentranslator.app.ui.StyleSurfaces
import com.screentranslator.app.voice.SpeechLanguage
import com.screentranslator.app.voice.SpeechModels
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Chooses a local recognizer and grants the capture permissions for one voice session. */
class VoiceSetupActivity : Activity() {
    private enum class SoundSource(val label: String) { MICROPHONE("麦克风"), PLAYBACK("应用播放声音") }
    private enum class StartStep { NONE, OVERLAY, RECORD_AUDIO, PROJECTION, SERVICE }
    private data class SettingsIssue(val message: String, val servicePage: Boolean = false)
    private data class PendingCapture(val projectionResult: Intent?)

    private val appearance = AppAppearance
    private val speechSupported = Process.is64Bit()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val models by lazy { SpeechModels(this) }
    private val repository by lazy { SettingsRepository(this) }
    private val hunyuan by lazy { HunyuanModel(this) }
    private val preferences by lazy { getSharedPreferences("voice_setup", MODE_PRIVATE) }
    private val languageButtons = linkedMapOf<SpeechLanguage, Button>()
    private val sourceButtons = linkedMapOf<SoundSource, Button>()
    private lateinit var modelStatus: TextView
    private lateinit var modelAction: Button
    private lateinit var modelProgress: ProgressBar
    private lateinit var sourceHint: TextView
    private lateinit var targetStatus: TextView
    private lateinit var settingsAction: Button
    private lateinit var sessionStatus: TextView
    private lateinit var start: Button
    private var language = SpeechLanguage.EN
    private var soundSource = SoundSource.MICROPHONE
    private var settings: AppSettings? = null
    private var step = StartStep.NONE
    private var pendingCapture: PendingCapture? = null
    private var downloadJob: Job? = null
    private var downloadStatus: String? = null
    private var downloadFailed = false
    private var downloadedBytes = 0L
    private var totalBytes = 0L
    private var downloadGeneration = 0
    private var startError: String? = null
    private val startTimeout = Runnable {
        if (step == StartStep.SERVICE && !VoiceTranslationService.running) {
            showStartError("语音翻译未能启动，请重试。")
        }
    }
    private val voiceStatus = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (step == StartStep.SERVICE && VoiceTranslationService.running) leaveForCaption()
            else refresh()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        language = SpeechLanguage.fromCode(savedInstanceState?.getString("language") ?: preferences.getString("language", null))
            ?: SpeechLanguage.EN
        soundSource = SoundSource.entries.firstOrNull { it.name == savedInstanceState?.getString("source") }
            ?: SoundSource.MICROPHONE
        step = StartStep.entries.firstOrNull { it.name == savedInstanceState?.getString("step") } ?: StartStep.NONE
        if (savedInstanceState?.getBoolean("awaiting_window_focus") == true) {
            pendingCapture = PendingCapture(savedInstanceState.getParcelable("projection_result", Intent::class.java))
        }
        if (savedInstanceState?.getBoolean("download_in_progress") == true) downloadStatus = "下载已暂停，可以继续下载。"
        window.setDecorFitsSystemWindows(false)
        buildUi()
    }

    override fun onStart() {
        super.onStart()
        registerReceiver(voiceStatus, IntentFilter(VoiceTranslationService.ACTION_STATUS_CHANGED), Context.RECEIVER_NOT_EXPORTED)
    }

    override fun onResume() {
        super.onResume()
        settings = runCatching { repository.load() }.getOrNull()
        if (step == StartStep.SERVICE) {
            if (VoiceTranslationService.running) {
                leaveForCaption()
                return
            }
            if (pendingCapture == null) {
                start.removeCallbacks(startTimeout)
                start.postDelayed(startTimeout, 8_000L)
            }
        }
        refresh()
    }

    override fun onStop() {
        unregisterReceiver(voiceStatus)
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("language", language.code)
        outState.putString("source", soundSource.name)
        outState.putString("step", step.name)
        outState.putBoolean("download_in_progress", downloadJob != null)
        pendingCapture?.let {
            outState.putBoolean("awaiting_window_focus", true)
            outState.putParcelable("projection_result", it.projectionResult)
        }
        super.onSaveInstanceState(outState)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || isFinishing || isDestroyed) return
        pendingCapture?.let {
            pendingCapture = null
            startVoice(it.projectionResult)
        }
    }

    override fun onDestroy() {
        start.removeCallbacks(startTimeout)
        scope.cancel()
        super.onDestroy()
    }

    private fun buildUi() {
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(appearance.page)
            setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(14), dp(22), dp(24))
        }
        scroll.addView(content, LinearLayout.LayoutParams(-1, -2))
        setContentView(scroll)
        scroll.requestApplyInsets()

        val heading = row()
        heading.addView(label("语音翻译", 24f, heading = true), LinearLayout.LayoutParams(0, -2, 1f))
        heading.addView(button("返回") { finish() }, LinearLayout.LayoutParams(-2, -2))
        content.addView(heading, layout(bottom = 14))

        val languageCard = card(content, "听取语言")
        SpeechLanguage.entries.chunked(2).forEach { group ->
            val choices = row()
            group.forEachIndexed { index, option ->
                val choice = button(option.label) { selectLanguage(option) }
                languageButtons[option] = choice
                choices.addView(choice, LinearLayout.LayoutParams(0, -2, 1f).apply {
                    if (index > 0) marginStart = dp(8)
                })
            }
            languageCard.addView(choices, layout(top = 8))
        }
        modelStatus = label("", 13f)
        languageCard.addView(modelStatus, layout(top = 10))
        modelProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progressTintList = ColorStateList.valueOf(appearance.accent)
            contentDescription = "语音模型下载进度"
        }
        languageCard.addView(modelProgress, layout(top = 6))
        modelAction = button("下载语音模型") {
            downloadJob?.cancel() ?: confirmDownload()
        }
        languageCard.addView(modelAction, layout(top = 8))

        val sourceCard = card(content, "声音来源")
        SoundSource.entries.forEach { source ->
            val choice = button(source.label) {
                soundSource = source
                startError = null
                refresh()
            }
            sourceButtons[source] = choice
            sourceCard.addView(choice, layout(top = 8))
        }
        sourceHint = label("", 13f)
        sourceCard.addView(sourceHint, layout(top = 8))

        val targetCard = card(content, "译文设置")
        targetStatus = label("", 14f)
        targetCard.addView(targetStatus, layout(top = 8))
        settingsAction = button("修改翻译设置") { openSettings(settingsIssue()?.servicePage == true) }
        targetCard.addView(settingsAction, layout(top = 8))

        sessionStatus = label("", 13f).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        content.addView(sessionStatus, layout(bottom = 8))
        start = button("开始语音翻译", primary = true) {
            if (VoiceTranslationService.running) stopService(Intent(this, VoiceTranslationService::class.java))
            else beginStart()
        }
        content.addView(start, layout())
    }

    private fun selectLanguage(option: SpeechLanguage) {
        if (option != language) {
            language = option
            preferences.edit().putString("language", option.code).apply()
            downloadStatus = null
            downloadFailed = false
            startError = null
        }
        refresh()
        if (!models.isInstalled(option)) confirmDownload()
    }

    private fun confirmDownload() {
        if (downloadJob != null || models.isInstalled(language)) return
        val selection = language
        AlertDialog.Builder(this)
            .setTitle("下载${selection.label}语音模型？")
            .setMessage("约 ${size(selection.downloadBytes)}。下载完成后可离线识别${selection.label}。")
            .setNegativeButton("取消", null)
            .setPositiveButton("下载") { _, _ -> download(selection) }
            .show()
    }

    private fun download(selection: SpeechLanguage) {
        downloadedBytes = 0L
        totalBytes = selection.downloadBytes
        downloadStatus = null
        downloadFailed = false
        val generation = ++downloadGeneration
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                models.download(selection) { processed, total ->
                    scope.launch progress@{
                        if (downloadJob == null || generation != downloadGeneration) return@progress
                        downloadedBytes = processed
                        totalBytes = total
                        renderModel()
                    }
                }
            } catch (cancelled: CancellationException) {
                downloadStatus = "下载已取消，可以继续下载。"
                throw cancelled
            } catch (_: Exception) {
                downloadFailed = true
                downloadStatus = "下载失败，请检查网络和可用存储空间后重试。"
            } finally {
                downloadJob = null
                if (!isDestroyed && !isFinishing) refresh()
            }
        }
        downloadJob = job
        job.start()
        refresh()
    }

    private fun refresh() {
        val running = VoiceTranslationService.running
        val editable = speechSupported && !running && step == StartStep.NONE && downloadJob == null
        languageButtons.forEach { (option, view) -> updateChoice(view, option == language, editable) }
        sourceButtons.forEach { (option, view) -> updateChoice(view, option == soundSource, editable) }
        sourceHint.text = if (soundSource == SoundSource.PLAYBACK) "仅听取允许录制的应用播放声音。"
            else "听取手机周围的声音。"
        renderModel()
        val config = settings
        val issue = settingsIssue()
        targetStatus.text = if (config == null) "翻译设置暂时无法读取。" else buildString {
            append("翻译成 ${config.targetLanguage}\n${config.translationMode.label}")
            if (LanguageCatalog.tagFor(config.targetLanguage) == language.code) append(" · 直接显示听取语言的字幕")
            else if (config.translationMode == TranslationMode.AI) append(" · 识别文字会发送到已配置的接口")
            issue?.message?.let { append("\n$it") }
        }
        targetStatus.setTextColor(if (issue == null) appearance.secondary else appearance.danger)
        settingsAction.isEnabled = step == StartStep.NONE && downloadJob == null
        sessionStatus.text = when {
            running -> VoiceTranslationService.statusText.ifBlank { "正在听取声音" }
            step == StartStep.SERVICE -> "正在启动语音翻译…"
            else -> startError.orEmpty()
        }
        sessionStatus.visibility = if (sessionStatus.text.isEmpty()) View.GONE else View.VISIBLE
        sessionStatus.setTextColor(if (startError != null && !running) appearance.danger else appearance.secondary)
        start.text = if (running) "结束语音翻译" else "开始语音翻译"
        start.isEnabled = running || (editable && issue == null)
    }

    private fun renderModel() {
        val downloading = downloadJob != null
        val installed = models.isInstalled(language)
        modelStatus.text = when {
            !speechSupported -> "语音识别需要在 64 位进程中运行。"
            downloading -> "正在下载${language.label}模型 ${size(downloadedBytes)} / ${size(totalBytes)}"
            installed -> "${language.label}识别模型已安装"
            downloadStatus != null -> downloadStatus
            else -> "${language.label}模型尚未安装 · 约 ${size(language.downloadBytes)}"
        }
        modelStatus.setTextColor(if (downloadFailed) appearance.danger else appearance.secondary)
        modelProgress.visibility = if (downloading) View.VISIBLE else View.GONE
        modelProgress.progress = if (totalBytes > 0) (downloadedBytes * 1000 / totalBytes).toInt().coerceIn(0, 1000) else 0
        modelAction.text = when {
            downloading -> "取消下载"
            downloadFailed -> "重试下载"
            else -> "下载语音模型"
        }
        modelAction.visibility = if (!speechSupported || (installed && !downloading)) View.GONE else View.VISIBLE
        modelAction.isEnabled = !VoiceTranslationService.running && step == StartStep.NONE
    }

    private fun settingsIssue(): SettingsIssue? {
        val config = settings ?: return SettingsIssue("请返回翻译设置重试。")
        val target = LanguageCatalog.tagFor(config.targetLanguage)
        if (target == language.code) return null
        return when (config.translationMode) {
            TranslationMode.FIREFOX -> when {
                language == SpeechLanguage.KO || language == SpeechLanguage.RU ->
                    SettingsIssue("轻量离线只支持英语、日语译中文。${language.label}翻译请选择 AI 或混元。")
                !config.translationMode.supportsTarget(target) -> SettingsIssue("轻量离线只能译成简体中文或繁体中文。")
                else -> null
            }
            TranslationMode.HUNYUAN -> when {
                !config.translationMode.supportsTarget(target) -> SettingsIssue("混元不支持当前译文语言。")
                !HunyuanModel.supportedDevice -> SettingsIssue("此设备无法运行混元，请选择其他翻译方式。")
                !hunyuan.installed -> SettingsIssue("请先在「服务」中下载或导入混元模型。", servicePage = true)
                else -> null
            }
            TranslationMode.AI -> {
                val uri = Uri.parse(config.baseUrl)
                if (uri.scheme != "https" || uri.host.isNullOrBlank() || uri.userInfo != null || uri.query != null ||
                    uri.fragment != null || config.apiKey.isBlank() || config.model.isBlank()) {
                    SettingsIssue("请在「服务」中填写有效的接口、API Key 和模型。", servicePage = true)
                } else null
            }
        }
    }

    private fun openSettings(servicePage: Boolean) {
        startActivity(Intent(this, MainActivity::class.java)
            .setAction(MainActivity.ACTION_OPEN_VOICE_SETTINGS)
            .putExtra(MainActivity.EXTRA_VOICE_SERVICES_PAGE, servicePage)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        finish()
    }

    private fun beginStart() {
        if (step != StartStep.NONE || downloadJob != null) return
        if (!models.isInstalled(language)) {
            confirmDownload()
            return
        }
        if (settingsIssue() != null) return
        startError = null
        if (!Settings.canDrawOverlays(this)) {
            AlertDialog.Builder(this)
                .setTitle("开启悬浮窗权限")
                .setMessage("随屏翻需要此权限，才能在其他应用上方显示翻译字幕。")
                .setNegativeButton("取消", null)
                .setPositiveButton("去设置") { _, _ ->
                    step = StartStep.OVERLAY
                    refresh()
                    runCatching {
                        startActivityForResult(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")), REQUEST_OVERLAY)
                    }.onFailure { showStartError("请在系统设置中允许随屏翻显示在其他应用上层。") }
                }
                .show()
        } else requestRecording()
    }

    private fun requestRecording() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            requestProjectionOrStart()
            return
        }
        step = StartStep.RECORD_AUDIO
        refresh()
        requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_RECORDING)
    }

    private fun requestProjectionOrStart() {
        if (soundSource == SoundSource.MICROPHONE) {
            startVoice(null)
            return
        }
        step = StartStep.PROJECTION
        refresh()
        runCatching {
            val projection = getSystemService(MediaProjectionManager::class.java)
            startActivityForResult(projection.createScreenCaptureIntent(), REQUEST_PROJECTION)
        }.onFailure { showStartError("未能打开系统播放声音授权，请重试。") }
    }

    @Deprecated("Maintains Activity request-code compatibility with system permission panels")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (isFinishing || isDestroyed) return
        when (requestCode) {
            REQUEST_OVERLAY -> if (Settings.canDrawOverlays(this)) requestRecording()
                else showStartError("尚未开启悬浮窗权限，无法显示字幕。")
            REQUEST_PROJECTION -> if (resultCode == RESULT_OK && data != null) startVoice(data)
                else showStartError("未授权听取播放声音。可重试，或切换为麦克风。")
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_RECORDING || isFinishing || isDestroyed) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) requestProjectionOrStart()
        else {
            showStartError("尚未授权录音，无法听取声音。")
            if (!shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
                AlertDialog.Builder(this)
                    .setTitle("开启录音权限")
                    .setMessage("可在系统的应用权限中允许随屏翻使用麦克风。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("去设置") { _, _ ->
                        runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }
                    }
                    .show()
            }
        }
    }

    private fun startVoice(projectionResult: Intent?) {
        if (isFinishing || isDestroyed) return
        if (VoiceTranslationService.running) {
            leaveForCaption()
            return
        }
        step = StartStep.SERVICE
        refresh()
        if (!hasWindowFocus()) {
            pendingCapture = PendingCapture(projectionResult)
            return
        }
        runCatching {
            startForegroundService(VoiceTranslationService.startIntent(this, language, projectionResult))
            getSharedPreferences(BubbleService.FLOW_PREFERENCES, MODE_PRIVATE).edit()
                .putBoolean(BubbleService.ENABLED_KEY, true).apply()
            start.postDelayed(startTimeout, 8_000L)
        }.onFailure { showStartError("未能启动语音翻译，请返回应用后重试。") }
    }

    private fun leaveForCaption() {
        step = StartStep.NONE
        start.removeCallbacks(startTimeout)
        moveTaskToBack(true)
        finish()
    }

    private fun showStartError(message: String) {
        pendingCapture = null
        step = StartStep.NONE
        startError = message
        refresh()
    }

    private fun updateChoice(button: Button, selected: Boolean, enabled: Boolean) {
        button.isSelected = selected
        button.isEnabled = enabled
        button.setTextColor(if (selected) appearance.accent else appearance.foreground)
        button.background = StyleSurfaces.control(this, if (selected) appearance.accentSurface else appearance.surfaceAlt,
            if (selected) appearance.accent else appearance.border)
    }

    private fun card(parent: LinearLayout, title: String) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(14), dp(16), dp(14))
        background = StyleSurfaces.surface(this@VoiceSetupActivity)
        addView(label(title, 16f, heading = true), layout())
        parent.addView(this, layout(bottom = 12))
    }

    private fun label(value: String, size: Float, heading: Boolean = false) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(if (heading) appearance.foreground else appearance.secondary)
        if (heading) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        isAccessibilityHeading = heading
    }

    private fun button(value: String, primary: Boolean = false, action: () -> Unit) = Button(this).apply {
        text = value
        textSize = 15f
        isAllCaps = false
        minHeight = dp(48)
        minimumHeight = dp(48)
        setPadding(dp(14), dp(8), dp(14), dp(8))
        stateListAnimator = null
        setTextColor(ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(appearance.disabled, if (primary) appearance.onAccent else appearance.foreground)))
        background = StyleSurfaces.control(this@VoiceSetupActivity, if (primary) appearance.accent else appearance.surfaceAlt,
            if (primary) null else appearance.border, appearance.surfaceAlt)
        setOnClickListener { action() }
    }

    private fun row() = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
    private fun layout(top: Int = 0, bottom: Int = 0) = LinearLayout.LayoutParams(-1, -2).apply {
        topMargin = dp(top)
        bottomMargin = dp(bottom)
    }
    private fun size(value: Long) = Formatter.formatShortFileSize(this, value)
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val REQUEST_OVERLAY = 2401
        private const val REQUEST_RECORDING = 2402
        private const val REQUEST_PROJECTION = 2403

        internal fun launchIntent(context: Context) = Intent(context, VoiceSetupActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }
}
