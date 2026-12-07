package com.screentranslator.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.InsetDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.text.method.PasswordTransformationMethod
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.ArrayAdapter
import android.widget.AdapterView
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedDispatcher
import com.screentranslator.app.data.AppSettings
import com.screentranslator.app.data.DeepSeekClient
import com.screentranslator.app.data.SettingsRepository
import com.screentranslator.app.data.LanguageCatalog
import com.screentranslator.app.data.HunyuanModel
import com.screentranslator.app.data.TranslationMode
import com.screentranslator.app.data.WORK_BACKGROUND_LIMIT
import com.screentranslator.app.core.NormalizedCaptureRegion
import com.screentranslator.app.data.captureRegionLabel
import com.screentranslator.app.data.captureRegionPresets
import com.screentranslator.app.data.limitWorkBackground
import com.screentranslator.app.data.normalizeWorkBackground
import com.screentranslator.app.ui.AppAppearance
import com.screentranslator.app.ui.CaptureAppPicker
import com.screentranslator.app.ui.StyleSurfaces
import com.screentranslator.app.voice.SpeechLanguage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Native settings and permission entry point. Screenshots never pass through this Activity. */
class MainActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var repository: SettingsRepository
    private val client = DeepSeekClient()

    private lateinit var endpoint: EditText
    private lateinit var secret: EditText
    private lateinit var model: EditText
    private lateinit var workBackground: EditText
    private lateinit var clearWorkBackground: Button
    private lateinit var sourceLanguage: Spinner
    private lateinit var language: Spinner
    private lateinit var translationMode: Spinner
    private lateinit var aiCard: LinearLayout
    private lateinit var offlineCard: LinearLayout
    private lateinit var localModeTitle: TextView
    private lateinit var offlineDescription: TextView
    private lateinit var modelActions: LinearLayout
    private lateinit var offlineStatus: TextView
    private lateinit var downloadModel: Button
    private lateinit var importModel: Button
    private val hunyuanModel by lazy { HunyuanModel(this) }
    private lateinit var captureAppButton: Button
    private var selectedCaptureApp: String? = null
    private lateinit var region: Spinner
    private lateinit var automatic: Switch
    private lateinit var blackPanel: Switch
    private lateinit var delay: SeekBar
    private lateinit var delayLabel: TextView
    private lateinit var connectionStatus: TextView
    private lateinit var settingsTitle: TextView
    private lateinit var sessionCard: LinearLayout
    private lateinit var sourceColumn: LinearLayout
    private lateinit var screenAutomation: LinearLayout
    private lateinit var sessionStatus: TextView
    private lateinit var sessionBadge: TextView
    private lateinit var sessionTitle: TextView
    private lateinit var permissionsStatus: TextView
    private lateinit var start: Button
    private lateinit var appTranslation: Button
    private lateinit var voice: Button
    private lateinit var stop: Button
    private lateinit var modelButton: Button
    private lateinit var testButton: Button
    private lateinit var voiceSettingsBack: Button
    private var updatingSettingsUi = false
    private var settingsAutoSaveReady = false
    private val autoSave = Runnable { persistSettingsChanges() }
    private lateinit var networkProgress: ProgressBar
    private val pages = mutableListOf<ScrollView>()
    private val pageButtons = mutableListOf<Button>()
    private var selectedPage = 0
    private val appearance = AppAppearance

    private var awaitingOverlay = false
    private var capturePending = false
    private var awaitingAccess = false
    private var accessConnectionDeadline = 0L
    private var busy = false
    private var initialLoadError = false
    private enum class ScreenCaptureMode { FULL, APP }
    private var captureAfterPermissions: ScreenCaptureMode? = null
    private var awaitingAppCapture = false
    private var appCapturePickerPackage: String? = null
    private var screenSettingsDialog: AlertDialog? = null
    private var leavingForSystemUi = false
    private var closingApp = false
    private var settingsVisit = 0
    private val flow by lazy { getSharedPreferences("app_flow", MODE_PRIVATE) }
    private val returnsToVoiceSetup get() = intent.getBooleanExtra(EXTRA_RETURN_TO_VOICE_SETUP, false)
    private lateinit var loadedSettings: AppSettings
    private data class Draft(val settings: AppSettings, val baseline: AppSettings, val page: Int)
    private val sessionRefresh = object : Runnable {
        override fun run() {
            refreshSessionState()
            sessionStatus.postDelayed(this, 1200)
        }
    }

    private val foreground get() = appearance.foreground
    private val secondary get() = appearance.secondary
    private val accent get() = appearance.accent
    private val pageColor get() = appearance.page
    private val borderColor get() = appearance.border
    private val errorColor get() = appearance.danger

    private var languages = LanguageCatalog.targets.map { it.label }
    private val sourceScripts = LanguageCatalog.sourceScripts.keys.toList()
    private var regions = captureRegionPresets.keys.toList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        awaitingAppCapture = !returnsToVoiceSetup && savedInstanceState?.getBoolean(STATE_AWAITING_APP_CAPTURE) == true
        appCapturePickerPackage = if (awaitingAppCapture) savedInstanceState?.getString(STATE_APP_CAPTURE_PICKER_PACKAGE) else null
        capturePending = awaitingAppCapture
        repository = SettingsRepository(this)
        val retained = lastNonConfigurationInstance as? Draft
        selectedPage = retained?.page ?: if (returnsToVoiceSetup && intent.getBooleanExtra(EXTRA_VOICE_SERVICES_PAGE, false)) 1 else 0
        val settings = retained?.settings ?: runCatching {
            repository.load()
        }.getOrElse {
            initialLoadError = true
            AppSettings()
        }
        loadedSettings = retained?.baseline ?: settings
        languages = LanguageCatalog.labelsIncluding(settings.targetLanguage)
        // PhoneWindow.getInsetsController() dereferences its DecorView internally.
        // setContentView must run first; ?. does not protect an exception inside the getter.
        buildUi(settings)
        // Never capture API credentials, including a stale frame while leaving settings.
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        window.setDecorFitsSystemWindows(false)
        updateSystemBars()
        onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) {
            minimizeToBubble()
        }
        if (initialLoadError || (settings.requiresApiCredentials && repository.credentialReadFailed)) {
            showConnectionStatus("保存的配置暂时无法读取，请重新填写，修改会自动保存。", true)
        }
        window.decorView.post {
            if (isFinishing || isDestroyed) return@post
            if (intent.action == ACTION_OPEN_VOICE_SETTINGS) {
                showVoiceTranslationSettings(intent)
            } else if (returnsToVoiceSetup) {
                return@post
            } else if (intent.action == ACTION_REQUEST_CAPTURE || intent.action == ACTION_REQUEST_APP_CAPTURE) {
                handleCaptureRequest(intent)
            } else if (!flow.getBoolean("onboarding_seen", false)) {
                flow.edit().putBoolean("onboarding_seen", true).apply()
                requestFloatingPermissions()
            }
        }
    }

    private fun buildUi(settings: AppSettings) {
        val shell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(pageColor)
        }
        setContentView(shell)
        shell.setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val keyboard = insets.getInsets(WindowInsets.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, keyboard.bottom))
            insets
        }
        shell.requestApplyInsets()
        settingsTitle = label("随屏翻", 27f, foreground, true).apply {
            setPadding(dp(22), dp(9), dp(22), dp(8))
            isAccessibilityHeading = true
        }
        shell.addView(settingsTitle, layout())
        val navigation = row().apply {
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = rounded(appearance.surface, 12)
        }
        listOf("翻译", "服务", "更多").forEachIndexed { index, name ->
            val item = button(name) { showPage(index) }.apply {
                minHeight = dp(44); setPadding(dp(8), dp(7), dp(8), dp(7)); contentDescription = name + "页面"
            }
            pageButtons += item
            navigation.addView(item, weighted(left = if (index == 0) 0 else 4))
        }
        shell.addView(navigation, layout(bottom = 6).apply { leftMargin = dp(22); rightMargin = dp(22) })
        val pageHost = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        shell.addView(pageHost, LinearLayout.LayoutParams(-1, 0, 1f))
        fun page(): LinearLayout {
            val scroll = ScrollView(this).apply { isFillViewport = true; clipToPadding = false }
            val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(22), dp(10), dp(22), dp(26)) }
            scroll.addView(body, ViewGroup.LayoutParams(-1, -2))
            pages += scroll
            pageHost.addView(scroll, LinearLayout.LayoutParams(-1, -1))
            return body
        }
        val home = page()
        sessionCard = card(home, inset = 12)
        val sessionHeader = row().apply {
            setPaddingRelative(dp(12), dp(5), dp(4), dp(5))
            background = rounded(appearance.accentSurface, 10, appearance.accentBorder)
        }
        val sessionCopy = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(4))
        }
        sessionTitle = label("屏幕翻译", 20f, foreground, true).apply {
            isAccessibilityHeading = true
        }
        sessionCopy.addView(sessionTitle, layout())
        sessionBadge = label("未开启", 12f, accent, true).apply {
            setPadding(dp(8), dp(3), dp(8), dp(3))
            background = rounded(appearance.surface, 6, appearance.accentBorder)
        }
        sessionCopy.addView(sessionBadge, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(5) })
        sessionStatus = label("尚未开启", 13f, secondary)
        sessionCopy.addView(sessionStatus, layout(top = 6))
        sessionHeader.addView(sessionCopy, weighted())
        sessionHeader.addView(ImageView(this).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            scaleType = ImageView.ScaleType.FIT_XY
            // The adaptive icon's foreground includes a transparent safe area for launcher masks.
            setImageDrawable(InsetDrawable(getDrawable(R.drawable.ic_launcher_cat_foreground), -.30f))
        }, LinearLayout.LayoutParams(dp(88), dp(88)))
        sessionCard.addView(sessionHeader, layout())
        start = button("开始屏幕翻译", primary = true) { beginStart() }
        appTranslation = button("应用翻译") { beginStart(ScreenCaptureMode.APP) }
        voice = button("语音翻译") { openVoiceSetup() }
        stop = button("停止") { stopTranslation() }
        for (action in listOf(start, appTranslation, voice, stop)) {
            action.minHeight = dp(52)
            action.letterSpacing = 0f
            action.setPaddingRelative(dp(6), dp(8), dp(6), dp(8))
        }
        sessionCard.addView(row().apply {
            addView(start, weighted(weight = 1.45f))
            addView(appTranslation, weighted(left = 6))
            addView(voice, weighted(left = 6))
            addView(stop, weighted(left = 6))
        }, layout(top = 10))
        val languageCard = card(home)
        val languageRow = row().apply { gravity = Gravity.TOP }
        sourceColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val targetColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        languageRow.addView(sourceColumn, weighted())
        languageRow.addView(targetColumn, weighted(left = 8))
        languageCard.addView(languageRow, layout())
        sourceLanguage = spinner(sourceColumn, "原文语言", LanguageCatalog.sourceScripts.values.toList(),
            sourceScripts.indexOf(settings.ocrScript))
        language = spinner(targetColumn, "翻译成", languages, languages.indexOf(settings.targetLanguage))
        translationMode = spinner(languageCard, "翻译模式", TranslationMode.entries.map { it.label }, settings.translationMode.ordinal)
        screenAutomation = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        languageCard.addView(screenAutomation, layout())
        screenAutomation.addView(View(this).apply { setBackgroundColor(borderColor) },
            LinearLayout.LayoutParams(-1, dp(1).coerceAtLeast(1)).apply { topMargin = dp(14); bottomMargin = dp(8) })
        automatic = preferenceSwitch("停止滚动后自动翻译", settings.autoTranslate)
        screenAutomation.addView(automatic, layout())
        screenAutomation.addView(label("滑动时收起译文，停下后继续阅读。", 12f, secondary), layout(top = 3))

        val service = page()
        service.addView(label("翻译服务", 22f, foreground, true), layout(top = 2, bottom = 16))
        val connection = card(service)
        aiCard = connection
        val serviceHeading = row()
        serviceHeading.addView(label("DeepSeek", 20f, foreground, true), weighted())
        serviceHeading.addView(label("兼容 API", 11f, accent, true).apply {
            setPadding(dp(9), dp(5), dp(9), dp(5)); background = rounded(appearance.accentSurface, 8, appearance.accentBorder)
        }, LinearLayout.LayoutParams(-2, -2))
        connection.addView(serviceHeading, layout(bottom = 20))
        endpoint = input(connection, "API 地址", "https://api.deepseek.com", settings.baseUrl).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        secret = input(connection, "API Key", "填写自己的 API Key", settings.apiKey).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            transformationMethod = PasswordTransformationMethod.getInstance()
            isSaveEnabled = false; importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        model = input(connection, "模型", "读取列表选择，或填写模型 ID", settings.model)
        modelButton = button("读取模型列表") { loadModels() }
        testButton = button("测试连接") { testConnection() }
        connection.addView(row().apply { addView(modelButton, weighted()); addView(testButton, weighted(left = 8)) }, layout(top = 2))
        networkProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true; visibility = View.GONE
            indeterminateTintList = android.content.res.ColorStateList.valueOf(accent)
        }
        connection.addView(networkProgress, LinearLayout.LayoutParams(-1, dp(4)).apply { topMargin = dp(12) })
        connectionStatus = label("可自动读取模型；接口不支持时，也可手动填写。", 12f, secondary)
        connection.addView(connectionStatus, layout(top = 14))
        addWorkBackgroundInput(connection, settings.workBackground)
        connection.addView(label("修改自动保存，密钥加密保存在本机。识别文字和世界观补充会发送至你配置的接口，截图不上传。",
            12f, secondary), layout(top = 14))
        offlineCard = card(service)
        localModeTitle = label("", 17f, foreground, true)
        offlineCard.addView(localModeTitle, layout(bottom = 10))
        offlineDescription = label("", 13f, secondary)
        offlineCard.addView(offlineDescription)
        downloadModel = button("下载模型") { prepareHunyuan("正在从魔搭下载模型…") { hunyuanModel.download() } }
        importModel = button("本地导入") { chooseModelFile() }
        modelActions = row().apply {
            addView(downloadModel, weighted())
            addView(importModel, weighted(left = 8))
        }
        offlineCard.addView(modelActions, layout(top = 10))
        offlineStatus = label("", 12f, secondary)
        offlineCard.addView(offlineStatus, layout(top = 8))
        refreshTranslationMode()

        val more = page()
        more.addView(label("更多设置", 22f, foreground, true), layout(top = 2, bottom = 16))
        val reading = card(more)
        sectionHeading(reading, "阅读偏好", bottom = 18)
        blackPanel = preferenceSwitch("黑框嵌入", repository.blackPanelEmbedding).apply {
            setOnCheckedChangeListener { _, enabled ->
                if (enabled != repository.blackPanelEmbedding) repository.blackPanelEmbedding = enabled
            }
        }
        reading.addView(blackPanel, layout())
        reading.addView(label("用半透明黑底和白字显示译文。", 12f, secondary), layout(bottom = 14))
        reading.addView(label("截屏模式", 13f, foreground, true), layout())
        captureAppButton = button("") { showCaptureAppPicker() }
        selectCaptureApp(settings.captureAppPackage)
        reading.addView(captureAppButton, layout(top = 5, bottom = 12))
        regions = regionOptions(settings.region)
        region = spinner(reading, "翻译范围", regions.map(::captureRegionLabel), regions.indexOf(settings.region))
        delayLabel = label("", 13f, secondary)
        reading.addView(delayLabel, layout(top = 3))
        delay = SeekBar(this).apply {
            max = 1150; progress = (settings.stableDelayMs.toInt() - 350).coerceIn(0, 1150)
            progressTintList = android.content.res.ColorStateList.valueOf(accent)
            thumbTintList = android.content.res.ColorStateList.valueOf(accent)
            contentDescription = "画面稳定等待时间，350 到 1500 毫秒"
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    updateDelayLabel()
                    if (fromUser) scheduleSettingsSave(debounce = true)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) { persistSettingsChanges() }
            })
        }
        reading.addView(delay, LinearLayout.LayoutParams(-1, dp(46)))
        updateDelayLabel()
        reading.addView(label("稍长的等待可以减少滚动期间的重复请求。", 12f, secondary))
        automatic.setOnCheckedChangeListener { _, enabled ->
            delay.isEnabled = enabled
            delay.alpha = if (enabled) 1f else .4f
            scheduleSettingsSave()
        }
        delay.isEnabled = settings.autoTranslate; delay.alpha = if (settings.autoTranslate) 1f else .4f
        val permissions = card(more)
        sectionHeading(permissions, "权限与后台")
        permissionsStatus = label("", 12f, secondary)
        permissions.addView(permissionsStatus, layout(top = 12, bottom = 12))
        permissions.addView(button("开启悬浮球 / 权限引导") { requestFloatingPermissions() }, layout(bottom = 8))
        permissions.addView(button("小米后台设置帮助") { showBackgroundHelp() })
        val tools = card(more)
        sectionHeading(tools, "工具与帮助", bottom = 14)
        tools.addView(button("打开英文测试页") { startActivity(Intent(this, DemoActivity::class.java)) }, layout(bottom = 8))
        tools.addView(button("查看本机诊断信息") { showDiagnostics() }, layout(bottom = 8))
        tools.addView(button("使用说明与支持范围") { showUsageGuide() })
        more.addView(button("收起为悬浮球", primary = true) {
            if (persistSettingsChanges()) {
                if (Settings.canDrawOverlays(this)) {
                    flow.edit().putBoolean("bubble_enabled", true).apply(); minimizeToBubble()
                } else requestFloatingPermissions()
            }
        }, layout(bottom = 12))
        more.addView(button("关闭悬浮球并完全退出") { exitApplication() }.apply { setTextColor(errorColor) }, layout(bottom = 12))
        voiceSettingsBack = button("返回语音翻译") { finishVoiceSettings() }
        shell.addView(voiceSettingsBack,
            layout(top = 8, bottom = 12).apply { leftMargin = dp(22); rightMargin = dp(22) })
        showSettingsScope(selectedPage)
        // The widgets can clamp unsupported legacy values. Their first layout is not a user edit.
        if (settings == loadedSettings) loadedSettings = collectSettings()
        bindSettingsAutoSave()
    }

    private fun showSettingsScope(page: Int) {
        val voiceSettings = returnsToVoiceSetup
        val screenVisibility = if (voiceSettings) View.GONE else View.VISIBLE
        settingsTitle.text = if (voiceSettings) "语音翻译设置" else "随屏翻"
        voiceSettingsBack.visibility = if (voiceSettings) View.VISIBLE else View.GONE
        sessionCard.visibility = screenVisibility
        sourceColumn.visibility = screenVisibility
        screenAutomation.visibility = screenVisibility
        pageButtons.last().visibility = screenVisibility
        showPage(page)
        refreshSessionState()
    }

    private fun showPage(index: Int) {
        val page = index.coerceIn(0, if (returnsToVoiceSetup) 1 else pages.lastIndex)
        if (page != selectedPage) {
            persistSettingsChanges()
            currentFocus?.clearFocus()
            getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                .hideSoftInputFromWindow(window.decorView.windowToken, 0)
        }
        selectedPage = page
        pages.forEachIndexed { i, view -> view.visibility = if (i == selectedPage) View.VISIBLE else View.GONE }
        pageButtons.forEachIndexed { i, view ->
            val selected = i == selectedPage
            view.isSelected = selected
            view.setTextColor(if (selected) accent else secondary)
            view.background = StyleSurfaces.control(this,
                fill = if (selected) appearance.accentSurface else appearance.surface,
                border = if (selected) appearance.accentBorder else null)
        }
    }

    private fun updateSystemBars() {
        val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        window.insetsController?.setSystemBarsAppearance(mask, mask)
        @Suppress("DEPRECATION")
        window.navigationBarColor = pageColor
    }

    private fun showUsageGuide() {
        AlertDialog.Builder(this).setTitle("关于随屏翻")
            .setMessage("在「翻译」选择模式和目标语言。Firefox 已内置日语和英语译中文。混元可在「服务」从魔搭下载或导入本地模型。AI 翻译在「服务」配置接口和模型。\n\n「原文语言」默认自动检测拉丁字母和中日韩文字。知道原文语言时，可直接选择对应选项，减少识别耗时。\n\n首次使用需要开启悬浮窗和随屏翻无障碍服务。全屏模式随前台应用切换，应用模式只翻译所选应用。两种模式都可以翻译整幅画面，也可以通过小球框选区域。\n\n截图在本地识别。AI 模式把识别文字发给所选接口，两个离线模式都在本机翻译。银行等受保护页面可能无法翻译。")
            .setPositiveButton("知道了", null).show()
    }

    private fun sectionHeading(parent: LinearLayout, title: String, bottom: Int = 0) {
        parent.addView(label(title, 17f, foreground, true), layout(bottom = bottom))
    }

    private fun preferenceSwitch(title: String, checked: Boolean) = Switch(this).apply {
        text = title; textSize = 15f; setTextColor(this@MainActivity.foreground)
        minHeight = dp(48); setPadding(0, dp(5), dp(2), dp(5)); isChecked = checked
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        thumbTintList = android.content.res.ColorStateList(states, intArrayOf(accent, secondary))
        trackTintList = android.content.res.ColorStateList(states, intArrayOf(appearance.accentBorder, appearance.surfaceAlt))
    }

    private fun collectSettings() = AppSettings(
        baseUrl = endpoint.text.toString().trim(),
        apiKey = secret.text.toString().trim(),
        model = model.text.toString().trim(),
        targetLanguage = languages[language.selectedItemPosition.coerceAtLeast(0)],
        ocrScript = sourceScripts[sourceLanguage.selectedItemPosition.coerceAtLeast(0)],
        autoTranslate = automatic.isChecked,
        stableDelayMs = (delay.progress + 350).toLong(),
        region = regions[region.selectedItemPosition.coerceAtLeast(0)],
        translationMode = selectedTranslationMode(),
        captureAppPackage = selectedCaptureApp,
        workBackground = normalizeWorkBackground(workBackground.text.toString()),
    )

    private fun addWorkBackgroundInput(parent: LinearLayout, value: String) {
        parent.addView(View(this).apply { setBackgroundColor(borderColor) },
            LinearLayout.LayoutParams(-1, dp(1).coerceAtLeast(1)).apply {
                topMargin = dp(18); bottomMargin = dp(14)
            })
        workBackground = input(parent, "世界观补充", "选填人物、称呼、术语或故事设定", limitWorkBackground(value)).apply {
            setSingleLine(false)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            gravity = Gravity.TOP or Gravity.START
            minLines = 3
            maxLines = 6
            filters = arrayOf(InputFilter { source, start, end, dest, dstart, dend ->
                if (start == end) null else {
                    val kept = Character.codePointCount(dest, 0, dstart) + Character.codePointCount(dest, dend, dest.length)
                    val pasted = source.subSequence(start, end).toString()
                    val allowed = limitWorkBackground(pasted, WORK_BACKGROUND_LIMIT - kept).length
                    if (allowed == pasted.length) null else source.subSequence(start, start + allowed)
                }
            })
        }
        val remaining = label("", 12f, secondary)
        clearWorkBackground = button("清空补充") { workBackground.text.clear() }
        parent.addView(row().apply {
            addView(remaining, weighted())
            addView(clearWorkBackground, LinearLayout.LayoutParams(-2, -2))
        }, layout(top = -8))
        fun updateRemaining() {
            val text = workBackground.text
            remaining.text = "还可填写 ${WORK_BACKGROUND_LIMIT - Character.codePointCount(text, 0, text.length)} 字"
            clearWorkBackground.isEnabled = !busy && text.isNotEmpty()
        }
        workBackground.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = updateRemaining()
        })
        updateRemaining()
    }

    private fun selectCaptureApp(packageName: String?) {
        selectedCaptureApp = packageName
        captureAppButton.text = when {
            !TranslationService.isAppCapture -> "全屏模式"
            packageName == null -> "应用模式 · 正在定位"
            else -> CaptureAppPicker.modeLabel(this, packageName)
        }
    }

    private fun showCaptureAppPicker() {
        if (returnsToVoiceSetup) return
        screenSettingsDialog = AlertDialog.Builder(this).setTitle("截屏模式")
            .setSingleChoiceItems(arrayOf("全屏模式", "应用模式 · 在系统对话框中选择单个应用"),
                if (TranslationService.isAppCapture) 1 else 0) { dialog, index ->
                dialog.dismiss()
                if (index == 0) selectFullScreenCapture() else beginStart(ScreenCaptureMode.APP)
            }
            .setNegativeButton("取消", null).show()
    }

    private fun selectedTranslationMode() = TranslationMode.entries[translationMode.selectedItemPosition.coerceAtLeast(0)]

    private fun refreshTranslationMode() {
        val mode = selectedTranslationMode()
        aiCard.visibility = if (mode == TranslationMode.AI) View.VISIBLE else View.GONE
        offlineCard.visibility = if (mode == TranslationMode.AI) View.GONE else View.VISIBLE
        localModeTitle.text = mode.label
        val mixed = mode == TranslationMode.HUNYUAN
        modelActions.visibility = if (mixed) View.VISIBLE else View.GONE
        offlineStatus.visibility = if (mixed) View.VISIBLE else View.GONE
        offlineDescription.text = if (mixed) "混元 Hy-MT2 1.8B 支持日语等语种直译。模型约 462 MB，可从魔搭下载或导入官方 GGUF。"
            else "已内置日语和英语译中文。安装后可直接断网使用。"
        if (mixed && !busy) {
            offlineStatus.text = when {
                !HunyuanModel.supportedDevice -> "本设备不支持混元，仍可选择轻量离线。"
                hunyuanModel.installed -> "混元模型已安装，可断网使用。"
                else -> "混元模型尚未安装。"
            }
            offlineStatus.setTextColor(secondary)
            downloadModel.isEnabled = HunyuanModel.supportedDevice && !hunyuanModel.installed
            importModel.isEnabled = HunyuanModel.supportedDevice
        }
        if (::permissionsStatus.isInitialized) refreshSessionState()
    }

    private fun validate(settings: AppSettings, requireKey: Boolean = false, requireModel: Boolean = false): Boolean =
        validate(settings, requireKey, requireModel, allowVoiceTranscriptTarget = false)

    private fun validate(settings: AppSettings, requireKey: Boolean, requireModel: Boolean,
                         allowVoiceTranscriptTarget: Boolean): Boolean {
        endpoint.error = null
        secret.error = null
        model.error = null
        if (!settings.requiresApiCredentials) {
            val target = LanguageCatalog.tagFor(settings.targetLanguage)
            val voiceTranscriptTarget = allowVoiceTranscriptTarget && SpeechLanguage.fromCode(target) != null
            if (!settings.translationMode.supportsTarget(target) && !voiceTranscriptTarget) {
                showPage(0)
                toast(if (settings.translationMode == TranslationMode.FIREFOX) "轻量离线支持译为中文。" else "混元暂不支持所选目标语言。")
                return false
            }
            if (requireModel && settings.translationMode == TranslationMode.HUNYUAN &&
                (!HunyuanModel.supportedDevice || !hunyuanModel.installed)) {
                showPage(1)
                toast(if (HunyuanModel.supportedDevice) "请先下载或导入混元模型。" else "本设备不支持混元，请选择轻量离线。")
                return false
            }
            return true
        }
        val uri = runCatching { Uri.parse(settings.baseUrl) }.getOrNull()
        if (uri?.scheme != "https" || uri.host.isNullOrBlank() || uri.userInfo != null || uri.query != null || uri.fragment != null) {
            showPage(1)
            endpoint.error = "请输入有效的 HTTPS 接口地址，不含账号、查询参数或锚点"
            endpoint.requestFocus()
            return false
        }
        if (requireKey && settings.apiKey.isBlank()) {
            showPage(1)
            secret.error = "请先填写 API Key"
            secret.requestFocus()
            return false
        }
        if (requireModel && settings.model.isBlank()) {
            showPage(1)
            model.error = "请先读取模型列表，或填写模型 ID"
            model.requestFocus()
            return false
        }
        return true
    }

    private fun syncSettingsFromRepository() {
        val saved = runCatching { repository.load() }.getOrNull() ?: return
        val draft = collectSettings()
        val baseline = loadedSettings
        updatingSettingsUi = true
        try {
            // Preserve any unsaved field independently of fresh values from the floating menu or another settings page.
            if (draft.baseUrl == baseline.baseUrl && draft.baseUrl != saved.baseUrl) endpoint.setText(saved.baseUrl)
            if (draft.apiKey == baseline.apiKey && draft.apiKey != saved.apiKey && !repository.credentialReadFailed) secret.setText(saved.apiKey)
            if (draft.model == baseline.model && draft.model != saved.model) model.setText(saved.model)
            if (draft.workBackground == baseline.workBackground && draft.workBackground != saved.workBackground) workBackground.setText(saved.workBackground)
            if (draft.ocrScript == baseline.ocrScript) sourceLanguage.setSelection(sourceScripts.indexOf(saved.ocrScript).coerceAtLeast(0))
            if (draft.targetLanguage == baseline.targetLanguage) {
                val choices = LanguageCatalog.labelsIncluding(saved.targetLanguage)
                if (choices != languages) {
                    languages = choices
                    language.adapter = spinnerAdapter(language.context, languages)
                }
                language.setSelection(languages.indexOf(saved.targetLanguage).coerceAtLeast(0))
            }
            if (draft.translationMode == baseline.translationMode) translationMode.setSelection(saved.translationMode.ordinal)
            if (draft.region == baseline.region) selectCaptureRegion(saved.region)
            if (draft.autoTranslate == baseline.autoTranslate) automatic.isChecked = saved.autoTranslate
            if (draft.stableDelayMs == baseline.stableDelayMs) delay.progress = (saved.stableDelayMs.toInt() - 350).coerceIn(0, 1150)
            val updated = collectSettings()
            loadedSettings = updated.copy(
                baseUrl = if (draft.baseUrl != baseline.baseUrl) baseline.baseUrl else updated.baseUrl,
                apiKey = if (draft.apiKey != baseline.apiKey) baseline.apiKey else updated.apiKey,
                model = if (draft.model != baseline.model) baseline.model else updated.model,
                workBackground = if (draft.workBackground != baseline.workBackground) baseline.workBackground else updated.workBackground,
                ocrScript = if (draft.ocrScript != baseline.ocrScript) baseline.ocrScript else updated.ocrScript,
                targetLanguage = if (draft.targetLanguage != baseline.targetLanguage) baseline.targetLanguage else updated.targetLanguage,
                translationMode = if (draft.translationMode != baseline.translationMode) baseline.translationMode else updated.translationMode,
                region = if (draft.region != baseline.region) baseline.region else updated.region,
                autoTranslate = if (draft.autoTranslate != baseline.autoTranslate) baseline.autoTranslate else updated.autoTranslate,
                stableDelayMs = if (draft.stableDelayMs != baseline.stableDelayMs) baseline.stableDelayMs else updated.stableDelayMs,
                captureAppPackage = saved.captureAppPackage,
            )
            refreshTranslationMode()
        } finally {
            updatingSettingsUi = false
        }
    }

    private fun bindSettingsAutoSave() {
        listOf(sourceLanguage, language, translationMode, region).forEach { spinner ->
            spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    if (spinner === translationMode) refreshTranslationMode()
                    scheduleSettingsSave()
                }
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
        }
        listOf(endpoint, secret, model, workBackground).forEach { field ->
            field.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    field.error = null
                    scheduleSettingsSave(debounce = true)
                }
            })
        }
        settingsAutoSaveReady = true
    }

    private fun scheduleSettingsSave(debounce: Boolean = false) {
        if (!settingsAutoSaveReady || updatingSettingsUi) return
        if (!debounce) persistSettingsChanges()
        else {
            window.decorView.removeCallbacks(autoSave)
            window.decorView.postDelayed(autoSave, 400L)
        }
    }

    private fun persistSettingsChanges(): Boolean {
        if (!settingsAutoSaveReady || updatingSettingsUi) return true
        window.decorView.removeCallbacks(autoSave)
        val draft = collectSettings().copy(captureAppPackage = loadedSettings.captureAppPackage).let {
            if (returnsToVoiceSetup) it.copy(ocrScript = loadedSettings.ocrScript, autoTranslate = loadedSettings.autoTranslate,
                stableDelayMs = loadedSettings.stableDelayMs, region = loadedSettings.region) else it
        }
        if (draft == loadedSettings) return true
        return try {
            repository.saveChanges(draft, loadedSettings)
            loadedSettings = draft
            true
        } catch (_: Exception) {
            // Keep every edited field in memory; retry on the next edit or when leaving the page.
            showConnectionStatus("设置自动保存失败，请重试。", true)
            toast("设置自动保存失败，请检查设备存储后重试。")
            false
        }
    }

    private fun saveSettings(requireCredentials: Boolean = false, onSaved: () -> Unit) =
        saveSettings(requireCredentials, allowVoiceTranscriptTarget = false, onSaved = onSaved)

    private fun saveSettings(requireCredentials: Boolean, allowVoiceTranscriptTarget: Boolean, draft: AppSettings? = null,
                             onSaved: () -> Unit) {
        if (busy || !persistSettingsChanges()) return
        val settings = draft ?: collectSettings()
        if (validate(settings, requireCredentials, requireCredentials, allowVoiceTranscriptTarget)) onSaved()
    }

    private fun finishVoiceSettings() {
        if (busy || !persistSettingsChanges()) return
        // Returning is always possible, even while the user is still filling out an incomplete configuration.
        // VoiceSetupActivity revalidates before automatically continuing a pending start.
        setResult(RESULT_OK)
        finish()
    }

    private fun loadModels() {
        if (busy) return
        val settings = collectSettings()
        if (!validate(settings, requireKey = true)) return
        scope.launch {
            setBusy(true)
            showConnectionStatus("正在读取模型列表…")
            try {
                val models = client.listModels(settings)
                if (models.isEmpty()) {
                    showConnectionStatus("接口没有返回模型。可手动填写模型 ID，再测试连接。", true)
                } else {
                    showConnectionStatus("发现 ${models.size} 个模型，请选择要使用的模型。")
                    val names = models.map { if (it.name == it.id) it.id else "${it.name}\n${it.id}" }.toTypedArray()
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("选择模型 · ${models.size} 个")
                        .setSingleChoiceItems(names, models.indexOfFirst { it.id == model.text.toString().trim() }) { dialog, index ->
                            model.setText(models[index].id)
                            if (persistSettingsChanges()) showConnectionStatus("已选择 ${models[index].id}。")
                            dialog.dismiss()
                        }
                        .setNegativeButton("取消", null)
                        .show()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                showConnectionStatus(error.message ?: "读取失败，请检查接口地址和 API Key。", true)
            } finally {
                setBusy(false)
            }
        }
    }

    private fun testConnection() {
        if (busy) return
        val settings = collectSettings()
        if (!validate(settings, requireKey = true, requireModel = true)) return
        scope.launch {
            setBusy(true)
            showConnectionStatus("正在测试所选模型，将发送一条简短翻译请求…")
            try {
                showConnectionStatus(client.testConnection(settings))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                showConnectionStatus(error.message ?: "连接失败，请检查网络和配置。", true)
            } finally {
                setBusy(false)
            }
        }
    }

    private fun prepareHunyuan(message: String, prepare: suspend () -> Unit) {
        if (busy) return
        scope.launch {
            setBusy(true)
            offlineStatus.setTextColor(secondary)
            offlineStatus.text = message
            try {
                prepare()
                offlineStatus.text = "混元模型已安装，可断网使用。"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                offlineStatus.setTextColor(errorColor)
                offlineStatus.text = error.message ?: "模型安装失败，请重试。"
            } finally {
                offlineStatus.announceForAccessibility(offlineStatus.text)
                setBusy(false)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun chooseModelFile() {
        if (busy) return
        val picker = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
        startActivityForResult(picker, IMPORT_HUNYUAN)
    }

    @Deprecated("Uses the Activity document picker")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_APP_CAPTURE) {
            if (returnsToVoiceSetup || !awaitingAppCapture) return
            awaitingAppCapture = false
            capturePending = false
            leavingForSystemUi = false
            val pickerPackage = appCapturePickerPackage
            appCapturePickerPackage = null
            if (resultCode == RESULT_OK && data != null && !isFinishing && !isDestroyed) {
                try {
                    startForegroundService(Intent(this, TranslationService::class.java)
                        .setAction(TranslationService.ACTION_START_APP)
                        .putExtra(TranslationService.EXTRA_APP_CAPTURE_RESULT, data)
                        .putExtra(TranslationService.EXTRA_APP_PICKER_PACKAGE, pickerPackage))
                } catch (_: Exception) {
                    toast("无法开启应用模式，请重新选择应用。")
                }
            }
            refreshSessionState()
            return
        }
        if (requestCode == IMPORT_HUNYUAN && resultCode == RESULT_OK) {
            data?.data?.let { uri -> prepareHunyuan("正在校验并导入模型…") { hunyuanModel.importFile(uri) } }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(STATE_AWAITING_APP_CAPTURE, awaitingAppCapture)
        outState.putString(STATE_APP_CAPTURE_PICKER_PACKAGE, appCapturePickerPackage)
        super.onSaveInstanceState(outState)
    }

    private fun setBusy(value: Boolean) {
        busy = value
        modelButton.isEnabled = !value
        testButton.isEnabled = !value
        downloadModel.isEnabled = !value && HunyuanModel.supportedDevice && !hunyuanModel.installed
        importModel.isEnabled = !value && HunyuanModel.supportedDevice
        translationMode.isEnabled = !value
        sourceLanguage.isEnabled = !value
        language.isEnabled = !value
        endpoint.isEnabled = !value
        secret.isEnabled = !value
        model.isEnabled = !value
        workBackground.isEnabled = !value
        clearWorkBackground.isEnabled = !value && workBackground.text.isNotEmpty()
        networkProgress.visibility = if (value) View.VISIBLE else View.GONE
        refreshSessionState()
    }

    private fun showConnectionStatus(message: String, error: Boolean = false) {
        connectionStatus.text = message
        connectionStatus.setTextColor(if (error) errorColor else accent)
        connectionStatus.announceForAccessibility(message)
    }

    private fun selectFullScreenCapture() {
        if (returnsToVoiceSetup) return
        if (TranslationService.isAppCapture) beginStart(ScreenCaptureMode.FULL)
        else selectCaptureApp(null)
    }

    private fun beginStart() = beginStart(ScreenCaptureMode.FULL)

    private fun beginStart(mode: ScreenCaptureMode) {
        if (returnsToVoiceSetup || capturePending || busy || captureAfterPermissions != null ||
            (mode == ScreenCaptureMode.FULL && TranslationService.isRunning && !TranslationService.isAppCapture)) return
        val visit = settingsVisit
        saveSettings(requireCredentials = true) {
            if (visit != settingsVisit || returnsToVoiceSetup || !isSettingsVisible || isFinishing || isDestroyed) return@saveSettings
            captureAfterPermissions = mode
            requestOverlayPermission()
        }
    }

    private fun handleCaptureRequest(request: Intent) {
        if (returnsToVoiceSetup) return
        val requestApp = request.action == ACTION_REQUEST_APP_CAPTURE
        request.action = null
        syncSettingsFromRepository()
        beginStart(if (requestApp) ScreenCaptureMode.APP else ScreenCaptureMode.FULL)
    }

    private fun openVoiceSetup() {
        if (busy) return
        if (isSettingsVisible && !isFinishing && !isDestroyed && persistSettingsChanges()) {
            startActivity(VoiceSetupActivity.launchIntent(this))
        }
    }

    private fun showVoiceTranslationSettings(request: Intent) {
        request.action = null
        if (returnsToVoiceSetup) {
            settingsVisit++
            awaitingOverlay = false
            awaitingAccess = false
            captureAfterPermissions = null
            awaitingAppCapture = false
            appCapturePickerPackage = null
            capturePending = false
            leavingForSystemUi = false
            screenSettingsDialog?.dismiss()
            screenSettingsDialog = null
        }
        showSettingsScope(if (request.getBooleanExtra(EXTRA_VOICE_SERVICES_PAGE, false)) 1 else 0)
    }

    private fun requestFloatingPermissions() {
        captureAfterPermissions = null
        requestOverlayPermission()
    }

    private fun requestOverlayPermission() {
        if (returnsToVoiceSetup) return
        if (!Settings.canDrawOverlays(this)) {
            screenSettingsDialog = AlertDialog.Builder(this)
                .setTitle("先开启悬浮球权限")
                .setMessage("允许「显示在其他应用上层」后，离开配置界面，手机右侧会保留一个小圆球。\n\n目前只申请悬浮窗和通知；开始翻译时会引导开启随屏翻无障碍服务。你也可以先跳过，继续配置。")
                .setPositiveButton("去设置") { _, _ ->
                    awaitingOverlay = true
                    try {
                        leavingForSystemUi = true
                        startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                    } catch (_: Exception) {
                        awaitingOverlay = false
                        leavingForSystemUi = false
                        captureAfterPermissions = null
                        toast("无法打开权限页面，请到系统设置中为随屏翻开启悬浮窗权限。")
                    }
                }
                .setNegativeButton("稍后设置") { _, _ -> captureAfterPermissions = null }
                .setOnCancelListener { captureAfterPermissions = null }
                .show()
            return
        }
        requestNotificationPermission()
    }

    private fun requestNotificationPermission() {
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !flow.getBoolean("notification_requested", false)) {
            flow.edit().putBoolean("notification_requested", true).apply()
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
        } else {
            finishPermissionGuide()
        }
    }

    private fun finishPermissionGuide() {
        if (returnsToVoiceSetup || !Settings.canDrawOverlays(this)) return
        flow.edit().putBoolean("bubble_enabled", true).apply()
        refreshSessionState()
        if (captureAfterPermissions != null) {
            explainCapture()
        } else {
            toast("悬浮球已就绪。配置完成后按返回或 Home，右侧会保留小球。")
        }
    }

    private fun explainCapture() {
        if (capturePending || isFinishing) return
        if (ScreenAccessService.isConnected) { startWindowTranslation(); return }
        if (ScreenAccessService.isEnabled(this)) {
            awaitingAccess = true
            accessConnectionDeadline = SystemClock.uptimeMillis() + ACCESS_CONNECTION_TIMEOUT
            refreshSessionState()
            return
        }
        screenSettingsDialog = AlertDialog.Builder(this)
            .setTitle("开启随屏翻无障碍服务")
            .setMessage(
                "为避免原文虚影和译文闪动，需要你手动开启「随屏翻 · 屏幕翻译」无障碍服务。\n\n" +
                    "它用于读取当前应用窗口截图、判断滚动和显示不透明译文；不会自动点击或操作其他应用。只有你开启翻译时才采样。\n\n" +
                    "截图在本地识别，识别文字发送到你配置的翻译接口。随时可通过小球或通知结束翻译，也可在系统设置关闭此服务。"
            )
            .setPositiveButton("去无障碍设置") { _, _ ->
                awaitingAccess = true
                accessConnectionDeadline = 0L // The timer starts after returning from system settings.
                leavingForSystemUi = true
                try {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                } catch (_: Exception) {
                    awaitingAccess = false
                    leavingForSystemUi = false
                    captureAfterPermissions = null
                    toast("请打开系统设置 → 无障碍 → 已下载的应用 → 随屏翻，开启后返回。")
                }
            }
            .setNegativeButton("取消") { _, _ -> captureAfterPermissions = null }
            .setOnCancelListener { captureAfterPermissions = null }
            .show()
    }

    private fun startWindowTranslation() {
        awaitingAccess = false
        val mode = captureAfterPermissions ?: return
        captureAfterPermissions = null
        if (returnsToVoiceSetup || !ScreenAccessService.isConnected || capturePending || isFinishing) return
        if (mode == ScreenCaptureMode.APP) {
            requestSystemAppCapture()
            return
        }
        if (TranslationService.isRunning && !TranslationService.isAppCapture) return
        capturePending = true
        try {
            startForegroundService(Intent(this, TranslationService::class.java).setAction(TranslationService.ACTION_START))
            moveTaskToBack(true)
        } catch (_: Exception) {
            toast("未能启动全屏翻译，请稍后重试。")
        } finally {
            capturePending = false
        }
        refreshSessionState()
    }

    @Suppress("DEPRECATION")
    private fun requestSystemAppCapture() {
        capturePending = true
        awaitingAppCapture = true
        leavingForSystemUi = true
        try {
            val projection = getSystemService(MediaProjectionManager::class.java)
            val request = projection.createScreenCaptureIntent()
            appCapturePickerPackage = request.resolveActivity(packageManager)?.packageName ?: request.component?.packageName
            toast("在系统对话框中选择单个应用。")
            startActivityForResult(request, REQUEST_APP_CAPTURE)
        } catch (_: Exception) {
            awaitingAppCapture = false
            capturePending = false
            appCapturePickerPackage = null
            leavingForSystemUi = false
            toast("未能打开系统应用选择，请重试。")
        }
        refreshSessionState()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_NOTIFICATIONS) {
            refreshSessionState()
            // Denying notification permission does not prevent a foreground capture session.
            finishPermissionGuide()
        }
    }

    private fun stopTranslation() {
        when {
            VoiceTranslationService.running -> stopService(Intent(this, VoiceTranslationService::class.java))
            TranslationService.isRunning -> startService(Intent(this, TranslationService::class.java).setAction(TranslationService.ACTION_STOP))
            else -> {
                refreshSessionState()
                return
            }
        }
        stop.isEnabled = false
        sessionStatus.text = "正在停止…"
        stop.postDelayed({ if (!isDestroyed) refreshSessionState() }, 400)
    }

    private fun refreshSessionState() {
        if (!::sessionStatus.isInitialized) return
        val accessConnected = ScreenAccessService.isConnected
        val accessEnabled = accessConnected || ScreenAccessService.isEnabled(this)
        if (awaitingAccess && isSettingsVisible && !leavingForSystemUi) {
            if (accessConnected && captureAfterPermissions != null) {
                startWindowTranslation()
                return
            }
            val now = SystemClock.uptimeMillis()
            if (accessConnectionDeadline == 0L) accessConnectionDeadline = now + ACCESS_CONNECTION_TIMEOUT
            if (!accessEnabled || now >= accessConnectionDeadline) {
                awaitingAccess = false
                captureAfterPermissions = null
                if (accessEnabled) toast("无障碍权限已开启，但服务暂未连接。请稍后重试；无需重新授权。")
            }
        }
        val running = TranslationService.isRunning
        selectCaptureApp(repository.captureAppPackage.takeIf { TranslationService.isAppCapture })
        val voiceRunning = VoiceTranslationService.running
        val bubbleReady = flow.getBoolean("bubble_enabled", false) && Settings.canDrawOverlays(this)
        val selectedMode = selectedTranslationMode()
        val targetTag = LanguageCatalog.tagFor(languages[language.selectedItemPosition.coerceAtLeast(0)])
        val configurationHint = when {
            !selectedMode.supportsTarget(targetTag) -> "请选择当前模式支持的译文语言。"
            selectedMode == TranslationMode.AI && (secret.text.isBlank() || model.text.isBlank()) ->
                "请在「服务」页填写接口和模型。"
            selectedMode == TranslationMode.HUNYUAN && !HunyuanModel.supportedDevice -> "此设备可使用轻量离线翻译。"
            selectedMode == TranslationMode.HUNYUAN && !hunyuanModel.installed -> "请在「服务」页下载或导入混元模型。"
            else -> null
        }
        val starting = capturePending || awaitingAccess
        val canStart = !starting && captureAfterPermissions == null && !busy
        sessionBadge.text = when {
            starting -> "正在开启"
            running || voiceRunning -> "已开启"
            !Settings.canDrawOverlays(this) -> "待授权"
            configurationHint != null -> "待配置"
            else -> "未开启"
        }
        sessionStatus.text = when {
            awaitingAccess -> "正在等待 Android 连接已授权的无障碍服务…"
            capturePending -> "正在启动屏幕翻译…"
            voiceRunning -> VoiceTranslationService.statusText.ifBlank { "正在听取声音并显示翻译字幕。" }
            running -> TranslationService.statusText
            !Settings.canDrawOverlays(this) -> "请先开启悬浮窗权限。"
            configurationHint != null -> configurationHint
            !accessEnabled -> "开始时将引导开启随屏翻无障碍服务。"
            bubbleReady -> "悬浮球已就绪，离开后显示在右侧。"
            else -> "选择全屏翻译或应用翻译以开启。"
        }
        sessionTitle.text = when {
            voiceRunning -> "语音翻译"
            TranslationService.isAppCapture -> "应用翻译"
            running -> "全屏翻译"
            else -> "屏幕翻译"
        }
        sessionStatus.setTextColor(secondary)
        start.isEnabled = canStart
        start.visibility = if (running && !TranslationService.isAppCapture) View.GONE else View.VISIBLE
        start.text = if (starting) "正在开启…" else "全屏翻译"
        appTranslation.isEnabled = canStart
        appTranslation.visibility = if (returnsToVoiceSetup) View.GONE else View.VISIBLE
        if (::voice.isInitialized) {
            voice.isEnabled = canStart
            voice.visibility = if (voiceRunning || returnsToVoiceSetup) View.GONE else View.VISIBLE
        }
        stop.isEnabled = running || voiceRunning
        stop.visibility = if (running || voiceRunning) View.VISIBLE else View.GONE
        val overlay = if (Settings.canDrawOverlays(this)) "悬浮窗已授权" else "悬浮窗待授权"
        val notification = if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) "通知已授权" else "通知未开启"
        val access = when {
            accessConnected -> "无障碍已开启"
            accessEnabled -> "无障碍已授权 · 正在连接"
            else -> "翻译需开启无障碍"
        }
        permissionsStatus.text = "$overlay  ·  $notification\n$access"
    }

    override fun onResume() {
        super.onResume()
        isSettingsVisible = true
        leavingForSystemUi = false
        if (!VoiceTranslationService.running) BubbleService.hide(this)
        blackPanel.isChecked = repository.blackPanelEmbedding
        syncSettingsFromRepository()
        refreshSessionState()
        sessionStatus.removeCallbacks(sessionRefresh)
        sessionStatus.postDelayed(sessionRefresh, 1200)
        if (awaitingOverlay) {
            awaitingOverlay = false
            if (Settings.canDrawOverlays(this)) requestNotificationPermission()
            else {
                captureAfterPermissions = null
                toast("尚未允许悬浮窗，请授权后再开启。")
            }
        }
    }

    override fun onPause() {
        persistSettingsChanges()
        settingsVisit++
        isSettingsVisible = false
        sessionStatus.removeCallbacks(sessionRefresh)
        super.onPause()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (!leavingForSystemUi && !closingApp && !returnsToVoiceSetup) showStandbyBubble()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (returnsToVoiceSetup && (intent.action != ACTION_OPEN_VOICE_SETTINGS ||
                !intent.getBooleanExtra(EXTRA_RETURN_TO_VOICE_SETUP, false))) return
        setIntent(intent)
        if (intent.action == ACTION_REQUEST_CAPTURE || intent.action == ACTION_REQUEST_APP_CAPTURE) {
            window.decorView.post { if (!isFinishing && !isDestroyed) handleCaptureRequest(intent) }
        } else if (intent.action == ACTION_OPEN_VOICE_SETTINGS) {
            showVoiceTranslationSettings(intent)
        }
    }

    @Deprecated("Back dispatch fallback")
    override fun onBackPressed() { minimizeToBubble() }

    private fun showStandbyBubble() {
        if (!TranslationService.isRunning && flow.getBoolean("bubble_enabled", false) && Settings.canDrawOverlays(this)) {
            BubbleService.show(this)
        }
    }

    private fun minimizeToBubble() {
        if (returnsToVoiceSetup) { finish(); return }
        if (capturePending) return
        showStandbyBubble()
        moveTaskToBack(true)
    }

    private fun exitApplication() {
        closingApp = true
        flow.edit().putBoolean("bubble_enabled", false).apply()
        BubbleService.hide(this)
        stopService(Intent(this, VoiceTranslationService::class.java))
        if (TranslationService.isRunning) {
            startService(Intent(this, TranslationService::class.java).setAction(TranslationService.ACTION_EXIT))
        }
        finishAndRemoveTask()
    }

    private fun showBackgroundHelp() {
        AlertDialog.Builder(this)
            .setTitle("小米 / HyperOS 后台设置")
            .setMessage("如果小球被系统关闭，或点击小球不能打开设置，请在手机的应用设置中检查：\n\n• 悬浮窗权限\n• 后台弹出界面（若系统提供）\n• 电池策略是否限制后台运行\n\n翻译需要在无障碍设置的「已下载的应用」中开启「随屏翻 · 屏幕翻译」。若系统提示受限设置，请先在随屏翻的应用信息页面查看是否有「允许受限设置」选项，确认后由你手动开启。")
            .setPositiveButton("打开应用设置") { _, _ ->
                leavingForSystemUi = true
                runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }
                    .onFailure { leavingForSystemUi = false; toast("请手动进入系统设置 → 应用 → 随屏翻。") }
            }.setNegativeButton("知道了", null).show()
    }

    private fun showDiagnostics() {
        val report = CrashDiagnostics.report(this)
        AlertDialog.Builder(this).setTitle("本机诊断信息").setMessage(report)
            .setPositiveButton("复制") { _, _ ->
                getSystemService(android.content.ClipboardManager::class.java)
                    .setPrimaryClip(android.content.ClipData.newPlainText("随屏翻诊断", report))
                toast("已复制诊断信息，不包含 API Key 或屏幕文字。")
            }.setNegativeButton("关闭", null).show()
    }

    @Deprecated("Keep unsaved credentials in memory only across configuration changes")
    override fun onRetainNonConfigurationInstance(): Any = Draft(collectSettings(), loadedSettings, selectedPage)

    override fun onDestroy() {
        if (::sessionStatus.isInitialized) sessionStatus.removeCallbacks(sessionRefresh)
        window.decorView.removeCallbacks(autoSave)
        scope.cancel()
        super.onDestroy()
    }

    private fun updateDelayLabel() {
        if (::delay.isInitialized) delayLabel.text = "画面稳定等待：${delay.progress + 350} 毫秒"
    }

    private fun card(parent: LinearLayout, inset: Int = appearance.spacing): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val padding = dp(inset)
        setPadding(padding, padding, padding, padding)
        background = StyleSurfaces.surface(this@MainActivity)
        parent.addView(this, layout(bottom = 12))
    }

    private fun label(value: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setLineSpacing(dp(3).toFloat(), 1.05f)
    }

    private fun input(parent: LinearLayout, title: String, placeholder: String, value: String): EditText {
        val caption = label(title, 13f, foreground, true)
        parent.addView(caption, layout(bottom = 7))
        return EditText(this).apply {
            id = View.generateViewId()
            caption.labelFor = id
            hint = placeholder
            setText(value)
            textSize = 14f
            setTextColor(this@MainActivity.foreground)
            setHintTextColor(secondary)
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            background = rounded(appearance.surfaceAlt, appearance.buttonRadius)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            minHeight = dp(48)
            parent.addView(this, layout(bottom = 16))
        }
    }

    private fun regionOptions(currentRegion: String): List<String> = captureRegionPresets.keys.toList().let { presets ->
        if (NormalizedCaptureRegion.decode(currentRegion) != null) presets + currentRegion else presets
    }

    private fun selectCaptureRegion(currentRegion: String) {
        val choices = regionOptions(currentRegion)
        if (choices != regions) {
            regions = choices
            region.adapter = spinnerAdapter(region.context, regions.map(::captureRegionLabel))
        }
        region.setSelection(regions.indexOf(currentRegion).coerceAtLeast(0))
    }

    private fun spinner(parent: LinearLayout, title: String, values: List<String>, selected: Int): Spinner {
        val caption = label(title, 13f, foreground, true)
        parent.addView(caption, layout(bottom = 6))
        return Spinner(this, Spinner.MODE_DROPDOWN).apply {
            id = View.generateViewId()
            caption.labelFor = id
            adapter = spinnerAdapter(context, values)
            setSelection(selected.coerceAtLeast(0))
            background = rounded(appearance.surfaceAlt, appearance.buttonRadius)
            setPopupBackgroundDrawable(rounded(appearance.surface, appearance.radius))
            setPadding(dp(10), dp(2), dp(10), dp(2))
            minimumHeight = dp(50)
            parent.addView(this, layout(bottom = 12))
        }
    }

    private fun spinnerAdapter(widgetContext: Context, values: List<String>): ArrayAdapter<String> =
        object : ArrayAdapter<String>(widgetContext, android.R.layout.simple_spinner_item, values) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                super.getView(position, convertView, parent).apply {
                    val textView = this as TextView
                    textView.setTextColor(this@MainActivity.foreground)
                    textView.textSize = 15f
                    textView.setSingleLine(false)
                    textView.maxLines = 2
                    textView.ellipsize = TextUtils.TruncateAt.END
                    val arrow = widgetContext.getDrawable(R.drawable.ic_expand_more)?.mutate()?.apply {
                        setTint(secondary)
                        setBounds(0, 0, dp(14), dp(14))
                    }
                    textView.setCompoundDrawablesRelative(null, null, arrow, null)
                    textView.compoundDrawablePadding = dp(8)
                }

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View =
                super.getDropDownView(position, convertView, parent).apply {
                    val textView = this as TextView
                    textView.setTextColor(this@MainActivity.foreground)
                    setBackgroundColor(appearance.surface)
                    textView.textSize = 15f
                    setPadding(dp(18), dp(13), dp(18), dp(13))
                    textView.minHeight = dp(48)
                }
        }.also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }

    private fun button(value: String, primary: Boolean = false, action: () -> Unit) = Button(this).apply {
        text = value
        textSize = 14f
        isAllCaps = false
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(android.content.res.ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(if (primary) appearance.onAccent else accent, appearance.disabled)
        ))
        background = StyleSurfaces.control(this@MainActivity,
            fill = if (primary) accent else appearance.surfaceAlt,
            border = if (primary) null else borderColor,
            disabledFill = if (primary) appearance.accentSurface else null)
        minHeight = dp(50)
        minimumWidth = 0
        setPadding(dp(8), dp(8), dp(8), dp(8))
        elevation = 0f
        stateListAnimator = null
        setOnClickListener { action() }
    }

    private fun row() = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private fun layout(top: Int = 0, bottom: Int = 0) = LinearLayout.LayoutParams(-1, -2).apply {
        topMargin = dp(top)
        bottomMargin = dp(bottom)
    }

    private fun weighted(left: Int = 0, weight: Float = 1f) = LinearLayout.LayoutParams(0, -2, weight).apply {
        marginStart = dp(left)
    }

    private fun rounded(color: Int, radius: Int, stroke: Int = borderColor): Drawable =
        StyleSurfaces.surface(this, color, radius, stroke)

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    companion object {
        private const val IMPORT_HUNYUAN = 212
        private const val ACCESS_CONNECTION_TIMEOUT = 6_000L
        private const val REQUEST_APP_CAPTURE = 213
        private const val STATE_AWAITING_APP_CAPTURE = "awaiting_screen_app_capture"
        private const val STATE_APP_CAPTURE_PICKER_PACKAGE = "screen_app_capture_picker_package"
        const val ACTION_REQUEST_CAPTURE = "com.screentranslator.app.REQUEST_CAPTURE"
        const val ACTION_REQUEST_APP_CAPTURE = "com.screentranslator.app.REQUEST_APP_CAPTURE"
        internal const val ACTION_OPEN_VOICE_SETTINGS = "com.screentranslator.app.OPEN_VOICE_SETTINGS"
        internal const val EXTRA_VOICE_SERVICES_PAGE = "open_voice_services_page"
        internal const val EXTRA_RETURN_TO_VOICE_SETUP = "return_to_voice_setup"
        internal const val EXTRA_VOICE_SOURCE_LANGUAGE = "voice_source_language"
        @Volatile var isSettingsVisible: Boolean = false
            private set
        private const val REQUEST_NOTIFICATIONS = 1002
    }
}

