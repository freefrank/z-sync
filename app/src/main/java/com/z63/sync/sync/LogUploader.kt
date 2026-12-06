package com.z63.sync.sync

import android.content.Context
import android.os.Build
import com.z63.sync.App
import com.z63.sync.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.zip.GZIPOutputStream

/**
 * Sends the log to the receiver in `server/log-worker` (a Cloudflare Worker). Manual from the
 * Settings → 日志与记录, automatic after connection errors (at most every 10 minutes) and after a crash.
 */
object LogUploader {
    private const val AUTO_GAP_MS = 10 * 60_000L
    private const val PREFS = "log_upload"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    @Volatile private var lastAuto = 0L

    val configured get() = BuildConfig.LOG_TOKEN.isNotBlank() && BuildConfig.LOG_URL.isNotBlank()

    /** Returns the stored key on success. */
    suspend fun upload(reason: String): Result<String> = withContext(Dispatchers.IO) {
        if (!configured) return@withContext Result.failure(IllegalStateException("此版本未配置日志接收地址"))
        lock.withLock {
            runCatching {
                LogBook.flush()
                val body = gzip(collect(reason))
                val app = App.instance
                val q = listOf(
                    "device" to "${Build.MODEL}-${app.identityName.takeLast(6)}",
                    "reason" to reason,
                    "version" to BuildConfig.VERSION_NAME,
                ).joinToString("&") { (k, v) -> "$k=" + URLEncoder.encode(v, "UTF-8") }
                val c = URL("${BuildConfig.LOG_URL.trimEnd('/')}/upload?$q").openConnection() as HttpURLConnection
                try {
                    c.requestMethod = "POST"
                    c.connectTimeout = 15_000
                    c.readTimeout = 30_000
                    c.doOutput = true
                    c.setFixedLengthStreamingMode(body.size)
                    c.setRequestProperty("Authorization", "Bearer ${BuildConfig.LOG_TOKEN}")
                    c.setRequestProperty("Content-Type", "application/gzip")
                    c.outputStream.use { it.write(body) }
                    val code = c.responseCode
                    val text = (if (code in 200..299) c.inputStream else c.errorStream)
                        ?.bufferedReader()?.use { it.readText() }.orEmpty()
                    if (code !in 200..299) throw java.io.IOException("服务器返回 $code $text".trim())
                    JSONObject(text).optString("key", "?")
                } finally {
                    c.disconnect()
                }
            }.onSuccess {
                prefs().edit().putBoolean("pending", false).apply()
                LogBook.i("log", "日志已上传（$reason）：$it")
            }.onFailure {
                LogBook.w("log", "日志上传失败（$reason）", it)
            }
        }
    }

    /** Background upload after an error; throttled, and skipped when the user turned it off. */
    fun auto(reason: String) {
        if (!configured) return
        val now = System.currentTimeMillis()
        if (now - lastAuto < AUTO_GAP_MS) return
        lastAuto = now
        scope.launch {
            if (!App.instance.settings.current().logAutoUpload) return@launch
            if (upload(reason).isFailure) prefs().edit().putBoolean("pending", true).apply()
        }
    }

    /** Called once per process start: sends what a crash or an offline failure left behind. */
    fun onAppStart() {
        val p = prefs()
        val crashed = p.getBoolean("crashed", false)
        if (!crashed && !p.getBoolean("pending", false)) return
        p.edit().putBoolean("crashed", false).apply()
        auto(if (crashed) "crash" else "retry")
    }

    fun installCrashHandler() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching {
                LogBook.crash(e)
                prefs().edit().putBoolean("crashed", true).commit()
            }
            prev?.uncaughtException(t, e)
        }
    }

    private fun prefs() = App.instance.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private suspend fun collect(reason: String): ByteArray {
        val app = App.instance
        val s = app.settings.current()
        val st = app.engine.state.value
        val head = buildString {
            append("Z Sync ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) reason=$reason\n")
            append("client \"${app.identityName}\"; ${Build.MANUFACTURER} ${Build.MODEL}; Android ${Build.VERSION.RELEASE} SDK ${Build.VERSION.SDK_INT}\n")
            append("settings: mode=${s.mode} picks=${s.picks} scope=${s.scope} dest=${s.destination} threads=${s.threads} ")
            append("byDate=${s.separateByDate} byKind=${s.separateByKind} staHost=${s.staHost} apSsid=${s.apSsid} wake=${s.keepAliveWakeLock}\n")
            append("state: phase=${st.phase} camera=${st.camera} via=${st.via} done=${st.done} queued=${st.queued} failed=${st.failed} msg=${st.message}\n")
            append("history: ${app.history.count()} files\n\n")
        }
        val out = ByteArrayOutputStream()
        out.write(head.toByteArray())
        LogBook.files().forEach { f -> f.inputStream().use { it.copyTo(out) } }
        return out.toByteArray()
    }

    private fun gzip(b: ByteArray): ByteArray =
        ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(b) } }.toByteArray()
}
