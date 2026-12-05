package com.z63.sync.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import com.z63.sync.BuildConfig
import com.z63.sync.sync.LogBook
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * In-app update from GitHub Releases. The repo is public, so the latest release and its APK are
 * read without a token. Versions compare by name ("0.4.1"), since run numbers are not on GitHub.
 */
object Updater {
    private const val REPO = "freefrank/z-sync"

    data class Release(val name: String, val notes: String, val url: String, val sha256: String?, val size: Long)

    data class State(
        val checking: Boolean = false,
        /** A release newer than this build, once found. */
        val available: Release? = null,
        /** Result of the last manual check, shown under the version line. */
        val note: String? = null,
        /** Download progress 0..1 while downloading. */
        val progress: Float? = null,
        val error: String? = null,
        /** The user closed the prompt for this version name. */
        val dismissed: String? = null,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    private fun open(url: String, timeout: Int): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = timeout
            readTimeout = timeout * 2
            setRequestProperty("User-Agent", "ZSync/${BuildConfig.VERSION_NAME}")
        }

    /** "0.4.1" → [0, 4, 1]; a suffix such as "-ci.23" is ignored. */
    internal fun parts(v: String): List<Int> =
        v.removePrefix("v").substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }

    internal fun newer(a: String, b: String): Boolean {
        val x = parts(a)
        val y = parts(b)
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = x.getOrElse(i) { 0 } - y.getOrElse(i) { 0 }
            if (d != 0) return d > 0
        }
        return false
    }

    /** The latest (non-draft, non-prerelease) GitHub release, or null when there is none or it has no APK. */
    internal fun parse(json: String): Release? {
        val j = JSONObject(json)
        val assets = j.getJSONArray("assets")
        for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            if (!a.getString("name").endsWith(".apk")) continue
            return Release(
                name = j.getString("tag_name").removePrefix("v"),
                notes = j.optString("body"),
                url = a.getString("browser_download_url"),
                sha256 = a.optString("digest").takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:"),
                size = a.optLong("size"),
            )
        }
        return null
    }

    /**
     * Asks GitHub for the latest release. [manual] reports the outcome; the startup check
     * stays silent on failure, as the camera hotspot often leaves the phone without internet.
     */
    suspend fun check(manual: Boolean) {
        if (_state.value.checking) return
        _state.update { it.copy(checking = true, note = if (manual) "正在检查…" else it.note) }
        val r = withContext(Dispatchers.IO) {
            runCatching {
                val c = open("https://api.github.com/repos/$REPO/releases/latest", 8000)
                c.setRequestProperty("Accept", "application/vnd.github+json")
                try {
                    when (val code = c.responseCode) {
                        200 -> parse(c.inputStream.bufferedReader().use { it.readText() })
                        404 -> null
                        403, 429 -> throw IOException("GitHub 请求过于频繁，稍后再试")
                        else -> throw IOException("GitHub 返回 $code")
                    }
                } finally {
                    c.disconnect()
                }
            }
        }
        val rel = r.getOrNull()
        val newer = rel?.takeIf { newer(it.name, BuildConfig.VERSION_NAME) }
        _state.update {
            it.copy(
                checking = false,
                available = newer ?: it.available,
                note = when {
                    !manual -> it.note
                    r.isFailure -> "检查失败：${r.exceptionOrNull()?.message ?: "网络不可用"}"
                    newer != null -> null
                    else -> "已是最新版本"
                },
                dismissed = if (manual) null else it.dismissed,
            )
        }
        if (newer != null) LogBook.i("update", "发现新版本 ${newer.name}")
    }

    fun dismiss() = _state.update { it.copy(dismissed = it.available?.name, error = null) }

    /** Downloads, verifies and hands the APK to the system installer, which asks the user. */
    suspend fun install(ctx: Context) {
        val rel = _state.value.available ?: return
        if (_state.value.progress != null) return
        if (!ctx.packageManager.canRequestPackageInstalls()) {
            _state.update { it.copy(error = "请允许 Z Sync 安装应用，返回后再点更新") }
            ctx.startActivity(
                Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, android.net.Uri.parse("package:${ctx.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            return
        }
        _state.update { it.copy(progress = 0f, error = null) }
        val r = withContext(Dispatchers.IO) {
            runCatching {
                commit(ctx, download(ctx, rel))
            }
        }
        r.exceptionOrNull()?.let { e ->
            LogBook.w("update", "更新失败", e)
            _state.update { it.copy(progress = null, error = "更新失败：${e.message ?: e.javaClass.simpleName}") }
        }
    }

    private fun download(ctx: Context, rel: Release): File {
        val dir = File(ctx.cacheDir, "update").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val f = File(dir, "zsync-${rel.name}.apk")
        val md = MessageDigest.getInstance("SHA-256")
        val c = open(rel.url, 15_000)
        try {
            if (c.responseCode != 200) throw IOException("下载失败：服务器返回 ${c.responseCode}")
            val total = c.getHeaderField("content-length")?.toLongOrNull() ?: rel.size
            c.inputStream.use { inp ->
                f.outputStream().use { out ->
                    val buf = ByteArray(64 shl 10)
                    var done = 0L
                    while (true) {
                        val n = inp.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        md.update(buf, 0, n)
                        done += n
                        _state.update { it.copy(progress = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 0f) }
                    }
                }
            }
        } finally {
            c.disconnect()
        }
        val hex = md.digest().joinToString("") { "%02x".format(it) }
        if (rel.sha256 != null && !hex.equals(rel.sha256, ignoreCase = true)) {
            f.delete()
            throw IOException("安装包校验失败")
        }
        return f
    }

    private fun commit(ctx: Context, apk: File) {
        val pi = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(ctx.packageName)
            setSize(apk.length())
        }
        val id = pi.createSession(params)
        pi.openSession(id).use { s ->
            s.openWrite("base.apk", 0, apk.length()).use { out -> apk.inputStream().use { it.copyTo(out) }; s.fsync(out) }
            val intent = Intent(ctx, UpdateReceiver::class.java)
            val sender = PendingIntent.getBroadcast(ctx, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
            s.commit(sender.intentSender)
        }
        LogBook.i("update", "已提交安装 ${apk.name}")
    }

    internal fun onStatus(ctx: Context, intent: Intent) {
        when (val st = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                if (confirm != null) ctx.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            PackageInstaller.STATUS_SUCCESS -> _state.update { it.copy(progress = null) }
            else -> {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                LogBook.w("update", "安装未完成（$st）：$msg")
                _state.update {
                    it.copy(progress = null, error = if (st == PackageInstaller.STATUS_FAILURE_ABORTED) "已取消安装" else "安装失败：${msg ?: st}")
                }
            }
        }
    }
}

class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = Updater.onStatus(context, intent)
}
