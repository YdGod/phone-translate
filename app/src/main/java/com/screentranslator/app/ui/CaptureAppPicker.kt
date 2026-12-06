package com.screentranslator.app.ui

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import java.text.Collator

/** The system launcher query supplies the same package choices to settings and both floating menus. */
internal object CaptureAppPicker {
    data class App(val packageName: String, val label: String)

    fun apps(context: Context): List<App> {
        val packages = context.packageManager
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val collator = Collator.getInstance()
        val launchable = packages.queryIntentActivities(launcherIntent, PackageManager.ResolveInfoFlags.of(0))
            .mapNotNull { it.activityInfo?.applicationInfo }
            .filter { it.packageName != context.packageName }
            .distinctBy { it.packageName }
            .map { App(it.packageName, packages.getApplicationLabel(it).toString().ifBlank { it.packageName }) }
        val counts = launchable.groupingBy { it.label }.eachCount()
        return launchable.map { app ->
            if (counts.getValue(app.label) > 1) app.copy(label = "${app.label} (${app.packageName})") else app
        }.sortedWith { left, right -> collator.compare(left.label, right.label).takeIf { it != 0 }
            ?: left.packageName.compareTo(right.packageName) }
    }

    fun modeLabel(context: Context, packageName: String?): String = if (packageName == null) "全屏模式" else
        "应用模式 · ${appLabel(context, packageName)}"

    fun appLabel(context: Context, packageName: String): String {
        val packages = context.packageManager
        return try {
            val info = packages.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0))
            packages.getApplicationLabel(info).toString().ifBlank { packageName }
        } catch (_: PackageManager.NameNotFoundException) {
            packageName
        }
    }
}
