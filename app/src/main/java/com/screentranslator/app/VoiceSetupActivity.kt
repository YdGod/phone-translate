package com.screentranslator.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.media.projection.MediaProjectionConfig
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
import android.widget.Toast
import com.screentranslator.app.data.AppSettings
import com.screentranslator.app.data.HunyuanModel
import com.screentranslator.app.data.LanguageCatalog
import com.screentranslator.app.data.SettingsRepository
import com.screentranslator.app.data.TranslationMode
import com.screentranslator.app.ui.AppAppearance
import com.screentranslator.app.ui.StyleSurfaces
import com.screentranslator.app.voice.SpeechLanguage
import com.screentranslator.app.voice.SpeechModelProgress
import com.screentranslator.app.voice.SpeechModelStage
import com.screentranslator.app.voice.SpeechModels
import java.text.Collator
import java.util.concurrent.atomic.AtomicReference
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
    private enum class SoundSource(val label: String) {
        MICROPHONE("麦克风"), PLAYBACK("应用播放声音"), SINGLE_APP("仅听取单个应用"),
    }
    private data class PlaybackApp(val component: ComponentName, val label: String) {
        val packageName: String get() = component.packageName
    }
    private enum class StartStep {
        NONE, START_WHEN_VISIBLE, NEEDS_SETTINGS, EDIT_SETTINGS, EDIT_SETTINGS_TO_START,
        OVERLAY, RECORD_AUDIO, PROJECTION, SERVICE,
    }
    private data class SettingsIssue(val message: String, val servicePage: Boolean = false)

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
    private lateinit var playbackAppAction: Button
    private lateinit var targetStatus: TextView
    private lateinit var settingsAction: Button
    private lateinit var sessionStatus: TextView
    private lateinit var start: Button
    private var language = SpeechLanguage.EN
    private var soundSource = SoundSource.MICROPHONE
    private var playbackPackage: String? = null
    // Bind the grant and subsequent launch to the explicit package at request time.
    private var requestedPlaybackPackage: String? = null
    private var settings: AppSettings? = null
    private var step = StartStep.NONE
    private var resumed = false
    private var downloadJob: Job? = null
    private var downloadStatus: String? = null
    private var downloadFailed = false
    private var downloadProgress = SpeechModelProgress(SpeechModelStage.DOWNLOADING, 0L, 0L)
    private var downloadGeneration = 0
    private var startError: String? = null
    private val startTimeout = Runnable {
        if (step == StartStep.SERVICE && !VoiceTranslationService.running) {
            showStartError("语音翻译未能启动，请重试。")
        }
    }
    private val voiceStatus = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == SettingsRepository.ACTION_SETTINGS_CHANGED) {
                settings = runCatching { repository.load() }.getOrNull()
                if (resumed) refresh()
                return
            }
            when {
                step == StartStep.SERVICE && VoiceTranslationService.listening -> leaveForCaption()
                step == StartStep.SERVICE && !VoiceTranslationService.running ->
                    showStartError("语音翻译未能启动，请检查音源和模型后重试。")
                resumed -> refresh()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        language = SpeechLanguage.fromCode(savedInstanceState?.getString("language") ?: preferences.getString("language", null))
            ?: SpeechLanguage.EN
        val savedSource = savedInstanceState?.getString("source") ?: preferences.getString("source", null)
        soundSource = SoundSource.entries.firstOrNull { it.name == savedSource }
            ?: SoundSource.MICROPHONE
        playbackPackage = savedInstanceState?.getString(PLAYBACK_PACKAGE_KEY) ?: preferences.getString(PLAYBACK_PACKAGE_KEY, null)
        requestedPlaybackPackage = savedInstanceState?.getString("requested_playback_package")
        step = StartStep.entries.firstOrNull { it.name == savedInstanceState?.getString("step") } ?: StartStep.NONE
        readStartRequest(intent)
        if (savedInstanceState?.getBoolean("download_in_progress") == true) downloadStatus = "模型准备已暂停，可以继续。"
        window.setDecorFitsSystemWindows(false)
        buildUi()
        // Authorization may return while setup has paused; observe startup until it finishes.
        registerReceiver(voiceStatus, IntentFilter(VoiceTranslationService.ACTION_STATUS_CHANGED).apply {
            addAction(SettingsRepository.ACTION_SETTINGS_CHANGED)
        }, Context.RECEIVER_NOT_EXPORTED)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        settings = runCatching { repository.load() }.getOrNull()
        if (step == StartStep.SERVICE) {
            if (VoiceTranslationService.listening) {
                leaveForCaption()
                if (isFinishing) return
            }
            if (!VoiceTranslationService.running) {
                start.removeCallbacks(startTimeout)
                start.postDelayed(startTimeout, 8_000L)
            }
        }
        refresh()
        start.post { continueWhenVisible() }
    }

    override fun onPause() {
        resumed = false
        if (!isChangingConfigurations && (step == StartStep.START_WHEN_VISIBLE || step == StartStep.NEEDS_SETTINGS)) {
            step = StartStep.NONE
        }
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("language", language.code)
        outState.putString("source", soundSource.name)
        outState.putString(PLAYBACK_PACKAGE_KEY, playbackPackage)
        outState.putString("requested_playback_package", requestedPlaybackPackage)
        outState.putString("step", step.name)
        outState.putBoolean("download_in_progress", downloadJob != null)
        super.onSaveInstanceState(outState)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) continueWhenVisible()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (step == StartStep.START_WHEN_VISIBLE || step == StartStep.NEEDS_SETTINGS) step = StartStep.NONE
        readStartRequest(intent)
        refresh()
        continueWhenVisible()
    }

    override fun onDestroy() {
        start.removeCallbacks(startTimeout)
        unregisterReceiver(voiceStatus)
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
            contentDescription = "语音模型准备进度"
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
                preferences.edit().putString("source", source.name).apply()
                startError = null
                refresh()
            }
            sourceButtons[source] = choice
            sourceCard.addView(choice, layout(top = 8))
        }
        playbackAppAction = button("选择应用") { choosePlaybackApp() }
        sourceCard.addView(playbackAppAction, layout(top = 8))
        sourceHint = label("", 13f)
        sourceCard.addView(sourceHint, layout(top = 8))

        val targetCard = card(content, "译文设置")
        targetStatus = label("", 14f)
        targetCard.addView(targetStatus, layout(top = 8))
        settingsAction = button("修改翻译设置") {
            openSettings(settingsIssue()?.servicePage == true, continueStart = step == StartStep.NEEDS_SETTINGS)
        }
        targetCard.addView(settingsAction, layout(top = 8))

        sessionStatus = label("", 13f).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        content.addView(sessionStatus, layout(bottom = 8))
        start = button("开始语音翻译", primary = true) {
            if (VoiceTranslationService.running) stopService(Intent(this, VoiceTranslationService::class.java))
            else beginStart()
        }
        content.addView(start, layout())
    }

    private fun launcherIntent(targetPackage: String? = null) = Intent(Intent.ACTION_MAIN)
        .addCategory(Intent.CATEGORY_LAUNCHER).setPackage(targetPackage)

    private fun playbackApps(targetPackage: String? = null): List<PlaybackApp> {
        if (targetPackage != null && (targetPackage.isBlank() || targetPackage == packageName)) return emptyList()
        val flags = PackageManager.ResolveInfoFlags.of(0L)
        val candidates = try {
            packageManager.queryIntentActivities(launcherIntent(targetPackage), flags)
        } catch (_: SecurityException) {
            return emptyList()
        }
        return candidates.asSequence().mapNotNull { match ->
            val activity = match.activityInfo ?: return@mapNotNull null
            val pkg = activity.packageName ?: return@mapNotNull null
            val name = activity.name ?: return@mapNotNull null
            if (pkg == packageName || (targetPackage != null && pkg != targetPackage) || !activity.exported || !activity.enabled) {
                return@mapNotNull null
            }
            // AudioPlaybackCapture matches UIDs. Shared-UID apps cannot be isolated to a package.
            val valid = try {
                val info = packageManager.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0L))
                val app = info.applicationInfo
                info.sharedUserId == null && app != null && app.enabled && app.uid > 0 && app.uid != applicationInfo.uid
            } catch (_: PackageManager.NameNotFoundException) {
                false
            } catch (_: SecurityException) {
                false
            }
            if (!valid) return@mapNotNull null
            PlaybackApp(ComponentName(pkg, name), activity.applicationInfo?.loadLabel(packageManager)
                ?.toString()?.takeIf { it.isNotBlank() } ?: pkg)
        }.distinctBy { it.packageName }.toList()
    }

    private fun selectedPlaybackApp() = playbackPackage?.let { playbackApps(it).firstOrNull() }

    private fun choosePlaybackApp() {
        if (!isSetupEditable() || VoiceTranslationService.running || soundSource != SoundSource.SINGLE_APP) return
        val collator = Collator.getInstance()
        val apps = playbackApps().sortedWith { first, second ->
            collator.compare(first.label, second.label).takeUnless { it == 0 }
                ?: first.packageName.compareTo(second.packageName)
        }
        if (apps.isEmpty()) {
            showStartError("未找到可单独听取的应用。")
            return
        }
        val entries = apps.map { "${it.label}\n${it.packageName}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("选择要听取的应用")
            .setSingleChoiceItems(entries, apps.indexOfFirst { it.packageName == playbackPackage }) { dialog, index ->
                dialog.dismiss()
                val pkg = apps[index].packageName
                if (playbackApps(pkg).isEmpty()) {
                    showStartError("此应用已不可用，请另选一个应用。")
                    return@setSingleChoiceItems
                }
                playbackPackage = pkg
                preferences.edit().putString(PLAYBACK_PACKAGE_KEY, pkg).apply()
                startError = null
                refresh()
            }
            .setNegativeButton("取消", null)
            .show()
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
        downloadProgress = SpeechModelProgress(SpeechModelStage.DOWNLOADING, 0L, selection.downloadBytes)
        val latestStage = AtomicReference(SpeechModelStage.DOWNLOADING)
        downloadStatus = null
        downloadFailed = false
        val generation = ++downloadGeneration
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                models.download(selection) { event: SpeechModelProgress ->
                    latestStage.set(event.stage)
                    scope.launch progress@{
                        if (downloadJob == null || generation != downloadGeneration) return@progress
                        downloadProgress = event
                        renderModel()
                    }
                }
            } catch (cancelled: CancellationException) {
                downloadStatus = "模型准备已取消，可以继续。"
                throw cancelled
            } catch (_: Exception) {
                downloadFailed = true
                downloadStatus = when (latestStage.get()) {
                    SpeechModelStage.DOWNLOADING -> "下载失败，请检查网络和可用存储空间后重试。"
                    SpeechModelStage.VERIFYING -> "模型校验失败，请重试。"
                    SpeechModelStage.EXTRACTING -> "解包失败，请检查可用存储空间后重试。"
                    SpeechModelStage.INSTALLING -> "安装失败，请检查可用存储空间后重试。"
                }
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
        val editable = !running && speechSupported && isSetupEditable() && downloadJob == null
        languageButtons.forEach { (option, view) -> updateChoice(view, option == language, editable) }
        sourceButtons.forEach { (option, view) -> updateChoice(view, option == soundSource, editable) }
        val singleApp = soundSource == SoundSource.SINGLE_APP
        val targetApp = if (singleApp) selectedPlaybackApp() else null
        playbackAppAction.visibility = if (singleApp) View.VISIBLE else View.GONE
        playbackAppAction.isEnabled = editable && singleApp
        playbackAppAction.text = targetApp?.let { "已选：${it.label}（更换）" } ?: "选择应用"
        sourceHint.text = when (soundSource) {
            SoundSource.MICROPHONE -> "听取手机周围的声音。"
            SoundSource.PLAYBACK -> "通过系统共享授权听取允许录制的应用播放声音。"
            SoundSource.SINGLE_APP -> buildString {
                if (targetApp == null) {
                    append(if (playbackPackage == null) "请先选择一个应用。" else "上次选择的应用已不可用，请重新选择。")
                }
                append("系统可能显示“共享整个屏幕”，但本功能不录制屏幕，只听取所选应用允许录制的播放声音。")
            }
        }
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
        settingsAction.isEnabled = isSetupEditable() && downloadJob == null
        sessionStatus.text = when {
            running -> VoiceTranslationService.statusText.ifBlank { "正在听取声音" } + "\n译文设置自动生效；听取语言和声音来源需结束本次翻译后更改。"
            step == StartStep.SERVICE -> "正在启动语音翻译…"
            else -> startError.orEmpty()
        }
        sessionStatus.visibility = if (sessionStatus.text.isEmpty()) View.GONE else View.VISIBLE
        sessionStatus.setTextColor(if (startError != null && !running) appearance.danger else appearance.secondary)
        start.text = if (running) "结束语音翻译" else "开始语音翻译"
        start.isEnabled = running || (editable && models.isInstalled(language) && (!singleApp || targetApp != null))
    }

    private fun renderModel() {
        val downloading = downloadJob != null
        val installed = models.isInstalled(language)
        val progress = downloadProgress
        val determinate = progress.total > 0 && (progress.stage == SpeechModelStage.DOWNLOADING ||
            progress.stage == SpeechModelStage.EXTRACTING)
        val bytes = progress.bytes.coerceIn(0L, progress.total.coerceAtLeast(0L))
        modelStatus.text = when {
            !speechSupported -> "语音识别需要在 64 位进程中运行。"
            downloading -> {
                val phase = when (progress.stage) {
                    SpeechModelStage.DOWNLOADING -> "正在下载"
                    SpeechModelStage.VERIFYING -> "正在校验"
                    SpeechModelStage.EXTRACTING -> "正在解包"
                    SpeechModelStage.INSTALLING -> "正在安装"
                }
                val count = if (determinate) " ${size(bytes)} / ${size(progress.total)}" else "…"
                "$phase${language.label}模型$count"
            }
            installed -> "${language.label}识别模型已安装"
            downloadStatus != null -> downloadStatus
            else -> "${language.label}模型尚未安装 · 约 ${size(language.downloadBytes)}"
        }
        modelStatus.setTextColor(if (downloadFailed) appearance.danger else appearance.secondary)
        modelProgress.visibility = if (downloading) View.VISIBLE else View.GONE
        modelProgress.isIndeterminate = downloading && !determinate
        modelProgress.progress = if (determinate) (bytes * 1000 / progress.total).toInt() else 0
        modelAction.text = when {
            downloading && progress.stage == SpeechModelStage.DOWNLOADING -> "取消下载"
            downloading -> "取消安装"
            downloadFailed -> "重试"
            else -> "下载语音模型"
        }
        modelAction.visibility = if (!speechSupported || (installed && !downloading)) View.GONE else View.VISIBLE
        modelAction.isEnabled = !VoiceTranslationService.running && isSetupEditable()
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

    private fun isSetupEditable() = step == StartStep.NONE || step == StartStep.NEEDS_SETTINGS

    private fun readStartRequest(request: Intent) {
        val autoStart = request.getBooleanExtra(EXTRA_START_IMMEDIATELY, false)
        request.removeExtra(EXTRA_START_IMMEDIATELY)
        if (autoStart && isSetupEditable()) step = StartStep.START_WHEN_VISIBLE
    }

    private fun hasVisibleWindow() = resumed && hasWindowFocus() && !isFinishing && !isDestroyed

    private fun continueWhenVisible() {
        if (!hasVisibleWindow()) return
        if (step == StartStep.SERVICE && VoiceTranslationService.listening) {
            leaveForCaption()
            return
        }
        if (step != StartStep.START_WHEN_VISIBLE) return
        step = StartStep.NONE
        if (!speechSupported || VoiceTranslationService.running || downloadJob != null || !models.isInstalled(language)) {
            refresh()
            return
        }
        if (settingsIssue() != null) {
            step = StartStep.NEEDS_SETTINGS
            refresh()
            return
        }
        beginStart()
    }

    private fun openSettings(servicePage: Boolean, continueStart: Boolean) {
        if (!hasVisibleWindow()) return
        step = if (continueStart) StartStep.EDIT_SETTINGS_TO_START else StartStep.EDIT_SETTINGS
        refresh()
        startActivityForResult(Intent(this, MainActivity::class.java)
            .setAction(MainActivity.ACTION_OPEN_VOICE_SETTINGS)
            .putExtra(MainActivity.EXTRA_VOICE_SERVICES_PAGE, servicePage)
            .putExtra(MainActivity.EXTRA_RETURN_TO_VOICE_SETUP, true)
            .putExtra(MainActivity.EXTRA_VOICE_SOURCE_LANGUAGE, language.code), REQUEST_SETTINGS)
    }

    private fun beginStart() {
        if (!isSetupEditable() || !hasVisibleWindow() || downloadJob != null || !models.isInstalled(language)) return
        if (soundSource == SoundSource.SINGLE_APP && selectedPlaybackApp() == null) {
            choosePlaybackApp()
            return
        }
        settingsIssue()?.let { issue -> openSettings(issue.servicePage, continueStart = true); return }
        step = StartStep.NONE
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
        requestedPlaybackPackage = if (soundSource == SoundSource.SINGLE_APP) {
            selectedPlaybackApp()?.packageName ?: run {
                showStartError("所选应用不可用，请重新选择。")
                return
            }
        } else null
        step = StartStep.PROJECTION
        refresh()
        runCatching {
            val projection = getSystemService(MediaProjectionManager::class.java)
            val explanation = if (requestedPlaybackPackage != null) "系统共享授权仅用于所选应用的声音，不录制屏幕。"
                else "系统共享授权用来听取播放声音。"
            Toast.makeText(this, explanation, Toast.LENGTH_SHORT).show()
            // Audio-only playback does not create a VirtualDisplay. The service filters by the chosen app's UID.
            val display = MediaProjectionConfig.createConfigForDefaultDisplay()
            startActivityForResult(projection.createScreenCaptureIntent(display), REQUEST_PROJECTION)
        }.onFailure { showStartError("未能打开系统播放声音授权，请重试。") }
    }

    @Deprecated("Maintains Activity request-code compatibility with system permission panels")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (isFinishing || isDestroyed) return
        when (requestCode) {
            REQUEST_SETTINGS -> if (step == StartStep.EDIT_SETTINGS || step == StartStep.EDIT_SETTINGS_TO_START) {
                settings = runCatching { repository.load() }.getOrNull()
                val shouldContinue = step == StartStep.EDIT_SETTINGS_TO_START && resultCode == RESULT_OK && settingsIssue() == null
                step = if (shouldContinue) StartStep.START_WHEN_VISIBLE else StartStep.NONE
                refresh()
                continueWhenVisible()
            }
            REQUEST_OVERLAY -> if (step == StartStep.OVERLAY) {
                if (Settings.canDrawOverlays(this)) {
                    step = StartStep.START_WHEN_VISIBLE
                    continueWhenVisible()
                } else showStartError("尚未开启悬浮窗权限，无法显示字幕。")
            }
            REQUEST_PROJECTION -> if (step == StartStep.PROJECTION) {
                if (resultCode == RESULT_OK && data != null && soundSource != SoundSource.MICROPHONE) startVoice(data)
                else showStartError("未授权听取播放声音。可重试，或切换为麦克风。")
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_RECORDING || step != StartStep.RECORD_AUDIO || isFinishing || isDestroyed) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            step = StartStep.START_WHEN_VISIBLE
            continueWhenVisible()
        }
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
        val playback = soundSource != SoundSource.MICROPHONE
        val targetPackage = requestedPlaybackPackage
        if (playback != (projectionResult != null) || (soundSource == SoundSource.SINGLE_APP) != (targetPackage != null)) {
            showStartError("声音来源与授权不一致，请重新开始语音翻译。")
            return
        }
        if (targetPackage != null && playbackApps(targetPackage).isEmpty()) {
            showStartError("所选应用已不可用，请重新选择。")
            return
        }
        if (VoiceTranslationService.running) {
            requestedPlaybackPackage = null // This authorization did not start the listening session.
            step = StartStep.SERVICE
            if (VoiceTranslationService.listening) leaveForCaption() else refresh()
            return
        }
        if (!playback && !hasVisibleWindow()) {
            step = StartStep.START_WHEN_VISIBLE
            refresh()
            return
        }
        step = StartStep.SERVICE
        refresh()
        runCatching {
            startForegroundService(VoiceTranslationService.startIntent(this, language, projectionResult, targetPackage))
            getSharedPreferences(BubbleService.FLOW_PREFERENCES, MODE_PRIVATE).edit()
                .putBoolean(BubbleService.ENABLED_KEY, true).apply()
            start.postDelayed(startTimeout, 8_000L)
        }.onFailure { showStartError("未能启动语音翻译，请返回应用后重试。") }
    }

    private fun leaveForCaption() {
        if (isFinishing || isDestroyed) return
        val targetPackage = requestedPlaybackPackage
        // Do not foreground another app from the background. Wait for setup to regain focus.
        if (targetPackage != null && !hasVisibleWindow()) return
        step = StartStep.NONE
        requestedPlaybackPackage = null
        start.removeCallbacks(startTimeout)
        val opened = targetPackage?.let { pkg ->
            playbackApps(pkg).firstOrNull()?.let { app ->
                runCatching {
                    startActivity(launcherIntent(pkg).setComponent(app.component)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
                }.isSuccess
            } ?: false
        } ?: false
        if (targetPackage != null && !opened) {
            Toast.makeText(this, "无法自动打开应用，请手动打开所选应用。", Toast.LENGTH_LONG).show()
        }
        if (!opened && hasVisibleWindow()) moveTaskToBack(true)
        finish()
    }

    private fun showStartError(message: String) {
        start.removeCallbacks(startTimeout)
        step = StartStep.NONE
        requestedPlaybackPackage = null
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
        private const val REQUEST_SETTINGS = 2404
        private const val PLAYBACK_PACKAGE_KEY = "playback_package"
        private const val EXTRA_START_IMMEDIATELY = "start_voice_immediately"

        internal fun launchIntent(context: Context, startImmediately: Boolean = false) = Intent(context, VoiceSetupActivity::class.java).apply {
            putExtra(EXTRA_START_IMMEDIATELY, startImmediately)
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }
}
