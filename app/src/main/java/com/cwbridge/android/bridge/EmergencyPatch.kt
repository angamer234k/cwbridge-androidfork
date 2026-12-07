package com.cwbridge.android.bridge

import android.content.Context
import com.cwbridge.android.UpdateChecker
import com.cwbridge.android.data.Service
import com.cwbridge.android.data.ServiceConverters
import com.cwbridge.android.data.ServiceRepository
import com.cwbridge.android.data.UserFileStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Emergency / hot patches without shipping a new APK.
 *
 * Fetches a declarative JSON manifest (default: GitHub raw on this repo) and applies:
 *  - settings overrides (UserFileStore keys)
 *  - invoke command aliases (e.g. "llm" → "ai")
 *  - invoke command blocks (refuse known-bad commands)
 *  - feature flags
 *  - optional service JSON upserts
 *
 * Not arbitrary code execution. Safe enough to auto-pull on bridge start.
 *
 * Manifest shape (patches/latest.json):
 * {
 *   "id": "2026-12-07-ai-cancel",
 *   "minAppVersion": "2.17.0",
 *   "maxAppVersion": null,
 *   "message": "human readable note",
 *   "settings": { "ai_timeout_sec": "60" },
 *   "aliases": { "llm": "ai" },
 *   "blockCommands": [ "brokenCmd" ],
 *   "flags": { "ai_enabled": true },
 *   "services": [ { ...Service JSON... } ]
 * }
 */
object EmergencyPatch {

    const val DEFAULT_URL =
        "https://raw.githubusercontent.com/angamer234k/cwbridge-androidfork/main/patches/latest.json"

    private const val KEY_ENABLED = "patch_enabled"
    private const val KEY_URL = "patch_url"
    private const val KEY_LAST_ID = "patch_last_id"
    private const val KEY_LAST_MESSAGE = "patch_last_message"
    private const val KEY_LAST_APPLIED_AT = "patch_last_applied_at"
    private const val KEY_ETAG = "patch_etag"
    private const val KEY_ACTIVE_JSON = "patch_active_json"

    data class Active(
        val id: String,
        val message: String,
        val aliases: Map<String, String>,
        val blockCommands: Set<String>,
        val flags: Map<String, Boolean>,
        val appliedAtMs: Long,
    ) {
        fun isBlocked(command: String): Boolean =
            blockCommands.contains(command.trim().lowercase())

        fun resolveAlias(command: String): String {
            val c = command.trim().lowercase()
            return aliases[c] ?: c
        }

        fun flag(name: String, default: Boolean = true): Boolean =
            flags[name] ?: default
    }

    private val activeRef = AtomicReference<Active?>(null)
    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .build()
    private val serviceGson by lazy { ServiceConverters().gson }

    fun isEnabled(context: Context): Boolean {
        // Requires explicit privacy consent (telemetry + emergency patches).
        if (!PrivacyConsent.isGranted(context)) return false
        return UserFileStore.getBool(context, KEY_ENABLED, true)
    }

    fun setEnabled(context: Context, on: Boolean) {
        UserFileStore.putBool(context, KEY_ENABLED, on)
        // Turning patches on from API also implies consent.
        if (on) PrivacyConsent.setGranted(context, true)
    }

    fun url(context: Context): String =
        UserFileStore.getSetting(context, KEY_URL, DEFAULT_URL)?.trim().orEmpty()
            .ifBlank { DEFAULT_URL }

    fun setUrl(context: Context, url: String) {
        UserFileStore.putSetting(context, KEY_URL, url.trim())
    }

    fun active(): Active? = activeRef.get()

    fun status(context: Context): Map<String, Any?> {
        val a = activeRef.get()
        return mapOf(
            "consent" to PrivacyConsent.isGranted(context),
            "enabled" to isEnabled(context),
            "url" to url(context),
            "lastId" to (a?.id ?: UserFileStore.getSetting(context, KEY_LAST_ID, "")),
            "message" to (a?.message ?: UserFileStore.getSetting(context, KEY_LAST_MESSAGE, "")),
            "appliedAtMs" to (a?.appliedAtMs
                ?: UserFileStore.getSetting(context, KEY_LAST_APPLIED_AT, "0")?.toLongOrNull() ?: 0L),
            "aliases" to (a?.aliases ?: emptyMap<String, String>()),
            "blockCommands" to (a?.blockCommands?.toList() ?: emptyList<String>()),
            "flags" to (a?.flags ?: emptyMap<String, Boolean>()),
        )
    }

    /** Load last-applied patch from disk into memory (call on process start). */
    fun restoreFromDisk(context: Context) {
        val raw = UserFileStore.getSetting(context, KEY_ACTIVE_JSON, "")?.trim().orEmpty()
        if (raw.isEmpty()) return
        try {
            val applied = applyJson(context, JSONObject(raw), persist = false, force = true)
            if (applied != null) {
                LogBuffer.i("Patch", "restored id=${applied.id}")
            }
        } catch (t: Throwable) {
            LogBuffer.w("Patch", "restore failed: ${t.message}")
        }
    }

    /**
     * Fetch and apply the remote manifest.
     * @param force if false, skip when ETag / id unchanged
     */
    suspend fun pull(context: Context, force: Boolean = false): Result =
        withContext(Dispatchers.IO) {
            if (!isEnabled(context)) {
                return@withContext Result.Disabled
            }
            val endpoint = url(context)
            try {
                val reqBuilder = Request.Builder()
                    .url(endpoint)
                    .get()
                    .header("User-Agent", "CWBridge-Patch/1.0")
                    .header("Accept", "application/json")
                val etag = UserFileStore.getSetting(context, KEY_ETAG, "")?.trim().orEmpty()
                if (!force && etag.isNotEmpty()) {
                    reqBuilder.header("If-None-Match", etag)
                }
                client.newCall(reqBuilder.build()).execute().use { resp ->
                    if (resp.code == 304) {
                        LogBuffer.i("Patch", "not modified (etag)")
                        return@withContext Result.NotModified(activeRef.get()?.id)
                    }
                    if (!resp.isSuccessful) {
                        return@withContext Result.Failed("HTTP ${resp.code}")
                    }
                    val body = resp.body?.string()?.trim().orEmpty()
                    if (body.isEmpty()) return@withContext Result.Failed("empty body")
                    val json = try {
                        JSONObject(body)
                    } catch (t: Throwable) {
                        return@withContext Result.Failed("bad JSON: ${t.message}")
                    }
                    val newEtag = resp.header("ETag")?.trim().orEmpty()
                    if (newEtag.isNotEmpty()) {
                        UserFileStore.putSetting(context, KEY_ETAG, newEtag)
                    }
                    val id = json.optString("id", "").trim()
                    val lastId = UserFileStore.getSetting(context, KEY_LAST_ID, "")?.trim().orEmpty()
                    if (!force && id.isNotEmpty() && id == lastId && activeRef.get() != null) {
                        return@withContext Result.NotModified(id)
                    }
                    val applied = applyJson(context, json, persist = true, force = force)
                        ?: return@withContext Result.Failed("version gate or empty patch")
                    Result.Applied(applied)
                }
            } catch (t: Throwable) {
                LogBuffer.e("Patch", "pull failed: ${t.message}")
                Result.Failed(t.message ?: t.javaClass.simpleName)
            }
        }

    private fun applyJson(
        context: Context,
        json: JSONObject,
        persist: Boolean,
        force: Boolean,
    ): Active? {
        val id = json.optString("id", "").trim().ifBlank {
            "patch_${System.currentTimeMillis()}"
        }
        val minV = json.optString("minAppVersion", "").trim()
        val maxV = json.optString("maxAppVersion", "").trim()
        val appV = UpdateChecker(context).getCurrentVersion()
        if (minV.isNotEmpty() && compareVersions(appV, minV) < 0) {
            LogBuffer.w("Patch", "skip id=$id — app $appV < min $minV")
            return null
        }
        if (maxV.isNotEmpty() && compareVersions(appV, maxV) > 0) {
            LogBuffer.w("Patch", "skip id=$id — app $appV > max $maxV")
            return null
        }

        val message = json.optString("message", "").trim()
        val aliases = linkedMapOf<String, String>()
        json.optJSONObject("aliases")?.let { obj ->
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = obj.optString(k, "").trim().lowercase()
                if (k.isNotBlank() && v.isNotBlank()) {
                    aliases[k.trim().lowercase()] = v
                }
            }
        }
        val blocks = linkedSetOf<String>()
        json.optJSONArray("blockCommands")?.let { arr ->
            for (i in 0 until arr.length()) {
                val c = arr.optString(i, "").trim().lowercase()
                if (c.isNotEmpty()) blocks.add(c)
            }
        }
        val flags = linkedMapOf<String, Boolean>()
        json.optJSONObject("flags")?.let { obj ->
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                if (obj.has(k)) flags[k.trim()] = obj.optBoolean(k)
            }
        }

        // Settings overrides
        json.optJSONObject("settings")?.let { obj ->
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = obj.optString(k, "")
                if (k.isNotBlank()) {
                    UserFileStore.putSetting(context, k, v)
                    LogBuffer.i("Patch", "setting $k=${v.take(80)}")
                }
            }
        }

        // Optional service upserts
        json.optJSONArray("services")?.let { arr ->
            for (i in 0 until arr.length()) {
                val raw = arr.optJSONObject(i)?.toString() ?: continue
                try {
                    val svc = serviceGson.fromJson(raw, Service::class.java) ?: continue
                    if (svc.id.isBlank()) continue
                    val existing = ServiceRepository.getServiceById(svc.id)
                    if (existing == null) {
                        ServiceRepository.addService(svc)
                        LogBuffer.i("Patch", "service added ${svc.name} (${svc.id})")
                    } else {
                        ServiceRepository.updateService(svc)
                        LogBuffer.i("Patch", "service updated ${svc.name} (${svc.id})")
                    }
                } catch (t: Throwable) {
                    LogBuffer.w("Patch", "service[$i] failed: ${t.message}")
                }
            }
        }

        val now = System.currentTimeMillis()
        val active = Active(
            id = id,
            message = message,
            aliases = aliases,
            blockCommands = blocks,
            flags = flags,
            appliedAtMs = now,
        )
        activeRef.set(active)

        if (persist) {
            UserFileStore.putSetting(context, KEY_LAST_ID, id)
            UserFileStore.putSetting(context, KEY_LAST_MESSAGE, message)
            UserFileStore.putSetting(context, KEY_LAST_APPLIED_AT, now.toString())
            UserFileStore.putSetting(context, KEY_ACTIVE_JSON, json.toString())
        }

        LogBuffer.i(
            "Patch",
            "applied id=$id aliases=${aliases.size} blocks=${blocks.size} flags=${flags.size}",
        )
        if (message.isNotEmpty()) {
            LogBuffer.i("Patch", message.take(200))
        }
        return active
    }

    /** Compare dotted versions; non-numeric suffixes ignored. Higher → positive. */
    fun compareVersions(a: String, b: String): Int {
        fun parts(v: String): List<Int> =
            v.trim().removePrefix("v")
                .substringBefore("-")
                .substringBefore("_")
                .split('.')
                .map { it.filter { ch -> ch.isDigit() }.toIntOrNull() ?: 0 }
        val pa = parts(a)
        val pb = parts(b)
        val n = maxOf(pa.size, pb.size)
        for (i in 0 until n) {
            val x = pa.getOrElse(i) { 0 }
            val y = pb.getOrElse(i) { 0 }
            if (x != y) return x.compareTo(y)
        }
        return 0
    }

    sealed class Result {
        data class Applied(val active: Active) : Result()
        data class NotModified(val id: String?) : Result()
        object Disabled : Result()
        data class Failed(val reason: String) : Result()
    }
}
