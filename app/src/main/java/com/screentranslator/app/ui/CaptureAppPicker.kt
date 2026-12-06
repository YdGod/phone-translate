package com.screentranslator.app.ui

import android.content.Context
import android.content.pm.PackageManager

/** Formats the identity of a previously confirmed target for the capture controls. */
internal object CaptureAppPicker {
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
