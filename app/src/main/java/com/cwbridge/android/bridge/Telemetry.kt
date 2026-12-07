package com.cwbridge.android.bridge

import android.content.Context
import com.cwbridge.android.data.UserFileStore
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Opt-in telemetry + crash notes.
 *
 * Gated by [PrivacyConsent] ("Allow telemetry and optional emergency patches?").
 * Crash reports are stored locally always when consent is on; network upload is
 * prepared but only sent when a report endpoint is configured later.
 */
object Telemetry {

    private const val KEY_CONSENT = PrivacyConsent.KEY
    private const val DIR = "cwbridge_crashes"
    private val handlerInstalled = AtomicBoolean(false)

    fun isAllowed(context: Context): Boolean = PrivacyConsent.isGranted(context)

    /**
     * Install a process-wide uncaught-exception hook that writes a local crash
     * file when consent is on. Safe to call multiple times.
     */
    fun installCrashHook(context: Context) {
        if (!handlerInstalled.compareAndSet(false, true)) return
        val appCtx = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                if (isAllowed(appCtx)) {
                    writeCrash(appCtx, thread, throwable)
                }
            } catch (_: Throwable) {
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    fun writeCrash(context: Context, thread: Thread, throwable: Throwable) {
        if (!isAllowed(context)) return
        try {
            val dir = File(context.filesDir, DIR).also { it.mkdirs() }
            val file = File(dir, "crash_${System.currentTimeMillis()}.json")
            val body = JSONObject()
                .put("ts", System.currentTimeMillis())
                .put("thread", thread.name)
                .put("message", throwable.message ?: "")
                .put("type", throwable.javaClass.name)
                .put("stack", throwable.stackTraceToString().take(8000))
                .put("version", try {
                    context.packageManager.getPackageInfo(context.packageName, 0).versionName
                } catch (_: Throwable) {
                    "?"
                })
            file.writeText(body.toString())
            LogBuffer.e("Telemetry", "crash saved ${file.name}")
        } catch (t: Throwable) {
            LogBuffer.w("Telemetry", "crash save failed: ${t.message}")
        }
    }

    /** Count of local crash files waiting (upload not implemented yet). */
    fun pendingCrashCount(context: Context): Int {
        val dir = File(context.filesDir, DIR)
        if (!dir.isDirectory) return 0
        return dir.listFiles()?.count { it.name.startsWith("crash_") && it.name.endsWith(".json") } ?: 0
    }
}

/**
 * Single opt-in for emergency patches + future crash telemetry.
 * Default: off.
 */
object PrivacyConsent {
    const val KEY = "privacy_consent_telemetry_patches"

    fun isGranted(context: Context): Boolean =
        UserFileStore.getBool(context, KEY, false)

    fun setGranted(context: Context, granted: Boolean) {
        UserFileStore.putBool(context, KEY, granted)
        // Keep legacy patch_enabled in sync so older paths stay consistent.
        UserFileStore.putBool(context, "patch_enabled", granted)
        LogBuffer.i(
            "Privacy",
            if (granted) "telemetry + emergency patches ON"
            else "telemetry + emergency patches OFF",
        )
    }
}
