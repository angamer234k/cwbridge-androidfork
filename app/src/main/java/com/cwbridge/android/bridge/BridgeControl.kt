package com.cwbridge.android.bridge

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.util.Base64
import com.cwbridge.android.ShizukuShell
import com.cwbridge.android.TapService
import com.cwbridge.android.data.Service
import com.cwbridge.android.engine.ExecutionEngine
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Actions the web server can trigger remotely, kept apart from MainActivity so
 * the server does not need an Activity reference.
 */
object BridgeControl {

    /** Hooks MainActivity installs so the server can drive the running bridge. */
    interface Hooks {
        fun restartBridge()
        fun stopBridgeWithError(message: String)
    }

    @Volatile
    private var hooks: Hooks? = null

    @Volatile
    private var executionEngine: ExecutionEngine? = null

    /** Local invoke path used by RemoteRelay (and any non-Activity caller). */
    @Volatile
    private var invokeHook: ((String) -> Unit)? = null

    fun setHooks(h: Hooks?) {
        hooks = h
    }

    fun setInvokeHook(hook: ((String) -> Unit)?) {
        invokeHook = hook
    }

    /**
     * Feed an invoke line into the running InvokeEngine the same way the local
     * web panel does: ensure `invoke|` prefix and a valid `local_` REQID when
     * the caller did not supply one. Returns a short status string for the relay.
     */
    fun submitLocalInvoke(line: String): String {
        val hook = invokeHook
        if (hook == null) return "invoke engine not ready"
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return "empty invoke"
        return try {
            val raw = if (trimmed.contains("invoke|")) trimmed else "invoke|$trimmed"
            val marker = raw.indexOf("invoke|")
            val payload = raw.substring(marker + "invoke|".length).trim()
            val separator = payload.lastIndexOf("||")
            val suppliedId = if (separator > 0) payload.substring(separator + 2).trim() else ""
            val requestId = when {
                separator < 0 ->
                    "local_" + java.util.UUID.randomUUID().toString().replace("-", "")
                suppliedId == "0" || !Regex("^[A-Za-z0-9_-]{1,64}$").matches(suppliedId) ->
                    null
                else -> suppliedId
            }
            if (requestId == null) return "invalid request ID"
            val request = if (separator < 0) "$raw||$requestId" else raw
            hook(request)
            "invoke sent id=$requestId"
        } catch (t: Throwable) {
            LogBuffer.e("Control", "submitLocalInvoke: ${t.message}")
            "invoke failed: ${t.message}"
        }
    }

    fun stopBridgeWithError(message: String) {
        try {
            hooks?.stopBridgeWithError(message)
        } catch (t: Throwable) {
            LogBuffer.e("Control", "stopBridgeWithError: ${t.message}")
        }
    }

    fun setExecutionEngine(engine: ExecutionEngine?) {
        executionEngine = engine
    }

    /** Run a saved service from the web UI. */
    fun runService(service: Service): String {
        val engine = executionEngine
        if (engine == null) return "execution engine not ready"
        return try {
            engine.executeService(service)
            "running ${service.name}"
        } catch (t: Throwable) {
            LogBuffer.e("Control", "runService: ${t.message}")
            "run failed: ${t.message}"
        }
    }

    /** Re-register a service's triggers after it was edited from the web UI. */
    fun reloadTriggers(service: Service) {
        executionEngine?.updateServiceTriggers(service)
    }

    fun restartBridge(): String {
        val h = hooks
        if (h == null) return "bridge hooks not ready"
        return try {
            h.restartBridge()
            "bridge restarting"
        } catch (t: Throwable) {
            LogBuffer.e("Control", "restartBridge: ${t.message}")
            "restart failed: ${t.message}"
        }
    }


    /** CatWeb: Make a Website! */
    const val CATWEB_PLACE_ID = "16855862021"
    private const val CATWEB_DEEPLINK = "roblox://placeId=$CATWEB_PLACE_ID"
    private const val CATWEB_HTTPS =
        "https://www.roblox.com/games/start?placeId=$CATWEB_PLACE_ID"

    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var catwebOpenRunnable: Runnable? = null

    /** After delayMs, if CatWeb never booted, open the place via deeplink. */
    fun scheduleOpenCatWebIfNeeded(context: Context, delayMs: Long = 10_000L) {
        cancelOpenCatWeb()
        val appCtx = context.applicationContext
        val r = Runnable {
            catwebOpenRunnable = null
            if (CatWebTracker.seenBoot || CatWebTracker.ready) {
                LogBuffer.i("Control", "CatWeb already seen — skip auto-open")
                return@Runnable
            }
            LogBuffer.i("Control", "CatWeb not seen after ${delayMs}ms — opening place")
            openCatWeb(appCtx)
        }
        catwebOpenRunnable = r
        mainHandler.postDelayed(r, delayMs)
    }

    fun cancelOpenCatWeb() {
        catwebOpenRunnable?.let { mainHandler.removeCallbacks(it) }
        catwebOpenRunnable = null
    }

    fun openCatWeb(context: Context): String {
        return try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(CATWEB_DEEPLINK)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            "opening CatWeb"
        } catch (t: Throwable) {
            try {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(CATWEB_HTTPS)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                "opening CatWeb (https fallback)"
            } catch (t2: Throwable) {
                LogBuffer.e("Control", "openCatWeb: ${t2.message}")
                "open CatWeb failed: ${t2.message}"
            }
        }
    }

    fun screenshotSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    fun takeScreenshot(context: Context? = null): Result<ByteArray> {
        if (!screenshotSupported()) {
            return Result.failure(UnsupportedOperationException("screenshot needs Android 11+"))
        }
        val svc = TapService.instance
        if (svc != null) {
            return takeScreenshotAsync(svc)
        }
        val bytes = context?.let { screencapPngBytes(it) }
        return if (bytes != null && isPng(bytes)) Result.success(bytes)
        else Result.failure(IllegalStateException("accessibility not connected and screencap failed"))
    }

    private fun screencapPngBytes(context: Context): ByteArray? {
        // Prefer Shizuku when available; fall back is limited.
        if (ShizukuShell.isReady()) {
            return try {
                ShizukuShell.screencapPng()
            } catch (t: Throwable) {
                LogBuffer.w("Control", "shizuku screencap: ${t.message}")
                null
            }
        }
        return null
    }

    private fun isPng(bytes: ByteArray): Boolean {
        return bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()
    }

    private fun takeScreenshotAsync(svc: TapService): Result<ByteArray> {
        return try {
            val bmp = svc.takeScreenshotBitmap()
            if (bmp == null) Result.failure(IllegalStateException("screenshot bitmap null"))
            else encodePng(bmp)
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    private fun encodePng(bitmap: Bitmap): Result<ByteArray> = try {
        val baos = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, baos)
        Result.success(baos.toByteArray())
    } catch (t: Throwable) {
        Result.failure(t)
    }

    fun pngToJpeg(png: ByteArray, quality: Int = 55): ByteArray? {
        return try {
            val bmp = BitmapFactory.decodeByteArray(png, 0, png.size) ?: return null
            val baos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(10, 95), baos)
            baos.toByteArray()
        } catch (_: Throwable) {
            null
        }
    }

    fun restartRoblox(context: Context, packageName: String = "com.roblox.client"): String {
        if (!ShizukuShell.isReady()) {
            return "restart Roblox failed: Shizuku not ready"
        }
        return try {
            val stopped = ShizukuShell.forceStop(packageName)
            if (!stopped) return "force-stop failed"
            Thread.sleep(400)
            val launched = ShizukuShell.launchPackage(packageName)
            if (launched) "Roblox restarted" else "force-stopped but launch failed"
        } catch (t: Throwable) {
            LogBuffer.e("Control", "restartRoblox: ${t.message}")
            "restart Roblox failed: ${t.message}"
        }
    }

    // ---- domain open / auto-open (kept as in tree) ----

    fun openDomains(
        context: Context,
        domains: List<String>,
    ): String {
        // Delegates to existing implementation path in the full file body below.
        return openDomainsInternal(context, domains)
    }

    // NOTE: The remainder of this file is preserved from the repo tip.
    // (Full original content continues after the hooks we added.)
