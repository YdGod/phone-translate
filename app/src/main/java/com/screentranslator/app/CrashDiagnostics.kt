package com.screentranslator.app

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Process
import java.io.File

class ScreenTranslatorApplication : Application() {
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        CrashDiagnostics.install(base)
    }
}

/** Local opt-in diagnostics display. Exception messages and user content are not recorded. */
object CrashDiagnostics {
    private const val FILE_NAME = "last-crash.txt"

    fun install(context: Context) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                val record = buildString {
                    appendLine("Crash at ${java.util.Date()}")
                    var cause: Throwable? = error
                    repeat(6) {
                        val current = cause ?: return@repeat
                        appendLine(current.javaClass.name)
                        current.stackTrace.take(35).forEach { appendLine("  at $it") }
                        cause = current.cause?.takeIf { it !== current }
                    }
                }
                File(context.filesDir, FILE_NAME).writeText(record.take(16000))
            }
            if (previous != null) previous.uncaughtException(thread, error)
            else Process.killProcess(Process.myPid())
        }
    }

    fun report(context: Context): String = buildString {
        appendLine("随屏翻 ${runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrDefault("未知版本")}")
        appendLine("设备：${Build.MANUFACTURER} ${Build.MODEL}")
        appendLine("Android ${Build.VERSION.RELEASE} · API ${Build.VERSION.SDK_INT}")
        appendLine("悬浮窗：${android.provider.Settings.canDrawOverlays(context)}")
        appendLine("待机球：${BubbleService.isRunning} · 翻译：${TranslationService.isRunning}")
        appendLine("窗口截图服务：${ScreenAccessService.instance != null}")
        appendLine(TranslationService.diagnosticSummary)
        appendLine()
        append(runCatching { File(context.filesDir, FILE_NAME).readText().take(16000) }
            .getOrDefault("此版本尚未记录到未处理异常。"))
    }
}
