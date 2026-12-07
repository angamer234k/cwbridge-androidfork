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
            LogBuffer.i("Control", "no CatWeb boot in ${delayMs}ms — opening deeplink")
            openCatWeb(appCtx)
        }
        catwebOpenRunnable = r
        mainHandler.postDelayed(r, delayMs)
        LogBuffer.i("Control", "scheduled CatWeb auto-open in ${delayMs}ms")
    }

    fun cancelOpenCatWeb() {
        catwebOpenRunnable?.let { mainHandler.removeCallbacks(it) }
        catwebOpenRunnable = null
    }

    fun openCatWeb(context: Context): String {
        return try {
            val deep = Intent(Intent.ACTION_VIEW, Uri.parse(CATWEB_DEEPLINK)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try {
                context.startActivity(deep)
                LogBuffer.i("Control", "opened $CATWEB_DEEPLINK")
                "opening CatWeb (deeplink)"
            } catch (t: Throwable) {
                LogBuffer.w("Control", "deeplink failed: ${t.message} — https fallback")
                val web = Intent(Intent.ACTION_VIEW, Uri.parse(CATWEB_HTTPS)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(web)
                "opening CatWeb (https fallback)"
            }
        } catch (t: Throwable) {
            LogBuffer.e("Control", "openCatWeb: ${t.message}")
            "open CatWeb failed: ${t.message}"
        }
    }

    /** True when this device can take screenshots (Android 11+). */
    fun screenshotSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    /**
     * Prefer Shizuku `screencap` (works on many FLAG_SECURE surfaces like Roblox).
     * Fall back to AccessibilityService.takeScreenshot (Android 11+).
     */
    fun takeScreenshot(context: Context? = null): Result<ByteArray> {
        if (context != null && ShizukuShell.isReady()) {
            val bytes = screencapPngBytes(context)
            if (bytes != null) {
                LogBuffer.i("Control", "screenshot via Shizuku screencap (${bytes.size} bytes)")
                return Result.success(bytes)
            }
            LogBuffer.w("Control", "screencap failed — trying a11y")
        }
        val svc = TapService.instance
        if (svc != null && screenshotSupported()) {
            return takeScreenshotAsync(svc)
        }
        if (svc == null) {
            return Result.failure(
                IllegalStateException(
                    "screenshot failed: need Shizuku (screencap) or CWBridge Tap accessibility",
                ),
            )
        }
        return Result.failure(
            UnsupportedOperationException("screenshot needs Android 11 (API 30)+ or Shizuku"),
        )
    }

    private fun screencapPngBytes(context: Context): ByteArray? {
        // Prefer write to tmp + copy into app-readable path (full binary, no 2KB truncate).
        val dir = context.getExternalFilesDir(null) ?: context.cacheDir
        val dest = File(dir, "cw_screencap_web.png")
        try {
            if (dest.exists()) dest.delete()
        } catch (_: Throwable) {
        }
        val destPath = dest.absolutePath
        val tmp = "/data/local/tmp/cwbridge_cap.png"

        // Shell writes PNG, copies into our externalFilesDir, chmod so app can read.
        val copyCmds = listOf(
            "screencap -p $tmp && cp -f $tmp \"$destPath\" && chmod 644 \"$destPath\" && rm -f $tmp",
            "screencap -p /sdcard/cwbridge_cap.png && cp -f /sdcard/cwbridge_cap.png \"$destPath\" && chmod 644 \"$destPath\"",
            "screencap -p \"$destPath\" && chmod 644 \"$destPath\"",
        )
        for (cmd in copyCmds) {
            try {
                val (code, out) = ShizukuShell.exec(cmd, maxOut = 4000)
                LogBuffer.i(
                    "Control",
                    "screencap file exit=$code exists=${dest.exists()} size=${dest.length()} ${out.take(80)}",
                )
                if (code == 0 && dest.exists() && dest.length() > 1000L) {
                    val bytes = dest.readBytes()
                    if (isPng(bytes)) {
                        LogBuffer.i("Control", "screencap ok ${bytes.size} bytes via file")
                        return bytes
                    }
                    if (bytes.size > 5000) {
                        LogBuffer.i("Control", "screencap ok ${bytes.size} bytes file (no magic)")
                        return bytes
                    }
                }
            } catch (t: Throwable) {
                LogBuffer.w("Control", "screencap file: ${t.message}")
            }
        }

        // Fallback: base64 over stdout — needs large maxOut (old default was 2000 = thin strip)
        val b64Cmds = listOf(
            "screencap -p $tmp && base64 $tmp && rm -f $tmp",
            "screencap -p 2>/dev/null | base64",
        )
        for (cmd in b64Cmds) {
            try {
                val (code, out) = ShizukuShell.exec(cmd, maxOut = 0) // 0 = no truncate
                LogBuffer.i("Control", "screencap b64 exit=$code outLen=${out.length}")
                if (code != 0 || out.length < 500) continue
                val cleaned = out.replace("\n", "").replace("\r", "").replace(" ", "")
                val filtered = cleaned.filter {
                    it.isLetterOrDigit() || it == '+' || it == '/' || it == '='
                }
                if (filtered.length < 500) continue
                val bytes = Base64.decode(filtered, Base64.DEFAULT)
                if (bytes.size > 1000 && isPng(bytes)) {
                    LogBuffer.i("Control", "screencap ok ${bytes.size} bytes via b64")
                    return bytes
                }
                if (bytes.size > 5000) {
                    LogBuffer.i("Control", "screencap ok ${bytes.size} bytes b64 (no magic)")
                    return bytes
                }
            } catch (t: Throwable) {
                LogBuffer.w("Control", "screencap b64: ${t.message}")
            }
        }
        return null
    }

    private fun isPng(bytes: ByteArray): Boolean {
        if (bytes.size < 8) return false
        return bytes[0] == 0x89.toByte() &&
            bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() &&
            bytes[3] == 0x47.toByte()
    }

    private fun takeScreenshotAsync(svc: TapService): Result<ByteArray> {
        val latch = java.util.concurrent.CountDownLatch(1)
        var result: Result<ByteArray> = Result.failure(IllegalStateException("screenshot timed out"))
        try {
            svc.screenshot { bitmap ->
                result = if (bitmap == null) {
                    Result.failure(IllegalStateException("screenshot unavailable"))
                } else {
                    encodePng(bitmap)
                }
                latch.countDown()
            }
            latch.await(6, java.util.concurrent.TimeUnit.SECONDS)
        } catch (t: Throwable) {
            result = Result.failure(IllegalStateException(t.message ?: t::class.java.simpleName))
        }
        return result
    }

    private fun encodePng(bitmap: Bitmap): Result<ByteArray> = try {
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        Result.success(out.toByteArray())
    } catch (t: Throwable) {
        Result.failure(IllegalStateException("png encode failed: ${t.message}"))
    }

    /** Re-encode PNG bytes as JPEG for faster live-stream frames. */
    fun pngToJpeg(png: ByteArray, quality: Int = 55): ByteArray? {
        return try {
            val bmp = BitmapFactory.decodeByteArray(png, 0, png.size) ?: return null
            val out = ByteArrayOutputStream()
            val q = quality.coerceIn(20, 95)
            if (!bmp.compress(Bitmap.CompressFormat.JPEG, q, out)) return null
            out.toByteArray()
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Restart Roblox: force-stop it, then relaunch. Needs Shizuku to force-stop
     * without the app holding the kill permission; falls back to a plain launch.
     */
    fun restartRoblox(context: Context, packageName: String = "com.roblox.client"): String {
        CatWebTracker.armForNextReady()

        if (packageName.isBlank()) return "no Roblox package name configured"
        return try {
            LogBuffer.i("APP", "telling roblox to FULLY close and then calling launch")
            if (ShizukuShell.isReady()) {
                val (code, out) = ShizukuShell.exec("am force-stop $packageName")
                if (code == 0) {
                    LogBuffer.i("SHIZUKU", "OK, roblox killed")
                } else {
                    LogBuffer.w("SHIZUKU", "force-stop exit=$code ${out.take(120)}")
                }
                // Drop hung logcat --pid=old session so tail follows the new process
                LogcatReader.requestReconnect("restartRoblox")
                if (code != 0) return "force-stop failed: ${out.take(160)}"
            } else {
                LogBuffer.w("SHIZUKU", "not ready — cannot force-stop Roblox")
                return "force-stop needs Shizuku (open the Shizuku app and grant CWBridge)"
            }
            val launch = context.packageManager.getLaunchIntentForPackage(packageName)
            if (launch != null) {
                LogBuffer.i("APP", "starting roblox from scratch, this may take ~30s")
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(launch)
                LogBuffer.i("APP", "roblox started, waiting for official catweb ready line..")
                "Roblox restarting"
            } else {
                LogBuffer.w("APP", "no launch intent for $packageName — CatWeb deeplink")
                openCatWeb(context)
            }
        } catch (t: Throwable) {
            LogBuffer.e("APP", "restartRoblox: ${t.message}")
            "restart failed: ${t.message}"
        }
    }


    /**
     * Open domains in CatWeb: Ctrl+T, tap URL bar by percent coords, type, Enter.
     * Roblox is OpenGL so the a11y tree is empty. Ends with Ctrl+1 on first tab.
     */
    fun openDomains(
        domains: List<String>,
        urlBarXPct: Float = 50f,
        urlBarYPct: Float = 6f,
        pauseMs: Long = 1000L,
    ): String {
        if (domains.isEmpty()) return "no domains"
        val svc = TapService.instance
        val results = mutableListOf<String>()
        for ((i, raw) in domains.withIndex()) {
            val d = raw.trim()
            if (d.isEmpty()) continue
            LogBuffer.i("ROBOT", "opening domain ${i + 1}/${domains.size}: $d")
            // CatWeb mobile: tabs-count → + (Ctrl+T is PC-only per CatDocs)
            var opened = false
            if (ShizukuShell.isReady()) {
                opened = ShizukuShell.openNewTabByPlusTap()
            }
            if (!opened && svc != null) {
                // a11y: tabs-count region then +
                for ((px, py) in listOf(88f to 7f, 90f to 8f, 86f to 9f)) {
                    if (svc.clickAtPercent(px, py)) {
                        LogBuffer.i("ROBOT", "new tab via a11y @$px%,$py%")
                        opened = true
                        break
                    }
                }
                try { Thread.sleep(500) } catch (_: InterruptedException) {}
                for ((px, py) in listOf(92f to 8f, 95f to 12f, 92f to 92f, 50f to 92f)) {
                    svc.clickAtPercent(px, py)
                }
            }
            if (!opened) {
                LogBuffer.w("ROBOT", "new-tab failed for $d")
                results += "$d: new-tab failed (tabs-count / +)"
                continue
            }
            LogBuffer.i("ROBOT", "looking for URL bar...")
            try { Thread.sleep(400) } catch (_: InterruptedException) {}
            val tapped = svc?.clickAtPercent(urlBarXPct, urlBarYPct) == true
            if (!tapped) {
                LogBuffer.w("ROBOT", "URL bar tap failed for $d")
                results += "$d: URL-bar tap failed"
                continue
            }
            LogBuffer.i("ROBOT", "found, tapping n typing the start domain..")
            try { Thread.sleep(300) } catch (_: InterruptedException) {}
            val typed = ShizukuShell.isReady() && ShizukuShell.inputText(d)
            if (!typed) {
                LogBuffer.w("ROBOT", "type failed for $d (need Shizuku)")
                results += "$d: type failed (need Shizuku)"
                continue
            }
            try { Thread.sleep(200) } catch (_: InterruptedException) {}
            val enter = when {
                ShizukuShell.isReady() -> ShizukuShell.pressEnter()
                svc != null -> svc.pressEnter()
                else -> false
            }
            if (enter) {
                LogBuffer.i("ROBOT", "domain $d is opened")
                results += "$d: ok"
            } else {
                LogBuffer.w("ROBOT", "Enter failed for $d")
                results += "$d: Enter failed"
            }
            try { Thread.sleep(pauseMs) } catch (_: InterruptedException) {}
        }
        val ctrl1 = ShizukuShell.isReady() && ShizukuShell.pressCtrlNumber(1)
        results += if (ctrl1) "Ctrl+1 ok" else "Ctrl+1 failed"
        return results.joinToString("; ")
    }


    /** How many forced Roblox relaunches after a dead disconnect (no Reconnect). */
    @Volatile
    var disconnectFailsafe: Int = 0
        private set

    private const val MAX_FAILSAFE = 5

    fun bumpDisconnectFailsafe(): Int {
        disconnectFailsafe += 1
        LogBuffer.w("Control", "disconnect failsafe now=$disconnectFailsafe/$MAX_FAILSAFE")
        if (disconnectFailsafe >= MAX_FAILSAFE) {
            val msg =
                "Bridge stopped: Roblox disconnected $disconnectFailsafe times " +
                    "without recovery (failsafe limit $MAX_FAILSAFE). " +
                    "Open Roblox/CatWeb manually, then start the bridge again."
            stopBridgeWithError(msg)
        }
        return disconnectFailsafe
    }

    fun resetDisconnectFailsafe() {
        disconnectFailsafe = 0
    }

    /**
     * Called when CatWeb logs "finished". Opens the saved auto-load domain
     * in the current tab (no Ctrl+T — mobile CatWeb is not Chrome).
     * One open at a time: boot prints Finished more than once.
     */
    fun openDomainsOnCwLoad(context: Context): String {
        val domains = loadAutoOpenDomains(context)
        if (domains.isEmpty()) {
            LogBuffer.i("ROBOT", "catweb loaded — no auto-open domain configured")
            return "no auto-open domains"
        }
        val domain = domains.first()
        synchronized(domainOpenLock) {
            if (domainOpenRunning) {
                LogBuffer.i("ROBOT", "domain open already in progress — ignoring extra finished")
                return "busy"
            }
            domainOpenRunning = true
        }
        LogBuffer.i("ROBOT", "catweb loaded — opening starter domain $domain")
        return try {
            openSingleDomainOnLoad(domain)
        } finally {
            domainOpenRunning = false
        }
    }

    fun loadAutoOpenDomains(context: Context): List<String> {
        return try {
            com.cwbridge.android.data.UserFileStore.init(context.applicationContext)
            val raw = com.cwbridge.android.data.UserFileStore.getSetting(
                context.applicationContext,
                "auto_open_domains",
                "android.cw-b.rbx/new",
            ) ?: "android.cw-b.rbx/new"
            raw.lines().flatMap { it.split(",", ";") }.map { it.trim() }.filter { it.isNotEmpty() }
        } catch (t: Throwable) {
            LogBuffer.w("Control", "loadAutoOpenDomains: ${t.message}")
            emptyList()
        }
    }

    fun saveAutoOpenDomains(context: Context, domains: List<String>) {
        com.cwbridge.android.data.UserFileStore.init(context.applicationContext)
        com.cwbridge.android.data.UserFileStore.putSetting(
            context.applicationContext,
            "auto_open_domains",
            domains.joinToString("\n"),
        )
    }


    /**
     * Navigate the current CatWeb tab to [domain].
     * Waits until OCR actually sees "Search or type a URL" — the first
     * "Finished" line fires while the browser chrome is still loading,
     * and a blind tap at 6% hits the tab strip (y≈43px in landscape).
     */
    fun openSingleDomainOnLoad(domain: String): String {
        val d = domain.trim()
        if (d.isEmpty()) return "empty domain"
        val svc = TapService.instance
            ?: return "$d: no accessibility (need CWBridge Tap)"
        LogBuffer.i("ROBOT", "looking for URL bar (waiting until it is on screen)...")
        val queries = listOf("search or type a url", "type a url", "search or type")
        var hit: ScreenOcr.Hit? = null
        val attempts = 12
        for (i in 1..attempts) {
            hit = ScreenOcr.findAny(
                svc.applicationContext,
                queries,
                announceMiss = i == 1 || i == attempts,
            )
            if (hit != null) break
            if (i == 1 || i % 3 == 0) {
                LogBuffer.i("ROBOT", "URL bar not visible yet ($i/$attempts) — CatWeb still loading")
            }
            try {
                Thread.sleep(1500)
            } catch (_: InterruptedException) {
                return "$d: interrupted"
            }
        }
        val tapped = if (hit != null && hit.bitmapW > 0 && hit.bitmapH > 0) {
            val xp = hit.centerX / hit.bitmapW * 100f
            val yp = hit.centerY / hit.bitmapH * 100f
            LogBuffer.i(
                "ROBOT",
                "URL bar OCR \"${hit.text.take(32)}\" @ ${xp.toInt()}%,${yp.toInt()}%",
            )
            svc.clickAtPercent(xp, yp)
        } else {
            val dm = svc.resources.displayMetrics
            val landscape = dm.widthPixels > dm.heightPixels
            // Tabs occupy the top few percent. 6% is the tab strip in landscape
            // (this user's tap landed at y=43). The URL bar is the row under it.
            val yPct = if (landscape) 13f else 8f
            val orient = if (landscape) "landscape" else "portrait"
            LogBuffer.w(
                "ROBOT",
                "OCR never saw the URL bar — fallback tap 50%,${yPct.toInt()}% ($orient)",
            )
            svc.clickAtPercent(50f, yPct)
        }
        if (!tapped) {
            LogBuffer.w("ROBOT", "URL bar tap failed for $d")
            return "$d: URL bar tap failed"
        }
        LogBuffer.i("ROBOT", "URL bar tapped, typing $d")
        try { Thread.sleep(450) } catch (_: InterruptedException) {}
        val typed = if (ShizukuShell.isReady()) ShizukuShell.inputText(d) else svc.sendText(d)
        if (!typed) {
            LogBuffer.w("ROBOT", "type failed for $d (need Shizuku)")
            return "$d: type failed"
        }
        try { Thread.sleep(250) } catch (_: InterruptedException) {}
        val enter = if (ShizukuShell.isReady()) ShizukuShell.pressEnter() else svc.pressEnter()
        return if (enter) {
            LogBuffer.i("ROBOT", "submitted $d (typed + enter)")
            "$d: ok"
        } else {
            LogBuffer.w("ROBOT", "Enter failed for $d")
            "$d: Enter failed"
        }
    }

    private val domainOpenLock = Any()
    @Volatile private var domainOpenRunning = false

}
