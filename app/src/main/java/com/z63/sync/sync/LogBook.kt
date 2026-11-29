package com.z63.sync.sync

import android.content.Context
import android.os.Build
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * App log: a ring buffer for the UI plus a rotating file the user can export to report issues
 * (nothing here was verified against every camera body, so field logs matter).
 */
object LogBook {
    data class Line(val time: Long, val level: Char, val tag: String, val msg: String)

    private const val MAX_LINES = 400
    private const val MAX_FILE = 2L shl 20
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "logbook").apply { isDaemon = true } }
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    private val _lines = MutableStateFlow<List<Line>>(emptyList())
    val lines: StateFlow<List<Line>> = _lines
    private var file: File? = null

    fun init(ctx: Context) {
        file = File(ctx.filesDir, "zsync.log")
        i("app", "启动 ${Build.MANUFACTURER} ${Build.MODEL} Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
    }

    fun d(tag: String, msg: String) = add('D', tag, msg, null)
    fun i(tag: String, msg: String) = add('I', tag, msg, null)
    fun w(tag: String, msg: String, t: Throwable? = null) = add('W', tag, msg, t)
    fun e(tag: String, msg: String, t: Throwable? = null) = add('E', tag, msg, t)

    private fun add(level: Char, tag: String, msg: String, t: Throwable?) {
        val text = if (t != null) "$msg: ${t.javaClass.simpleName} ${t.message}" else msg
        when (level) {
            'E' -> Log.e("ZSync/$tag", text, t)
            'W' -> Log.w("ZSync/$tag", text, t)
            'I' -> Log.i("ZSync/$tag", text)
            else -> Log.d("ZSync/$tag", text)
        }
        val line = Line(System.currentTimeMillis(), level, tag, text)
        if (level != 'D') {
            val cur = _lines.value
            _lines.value = if (cur.size >= MAX_LINES) cur.drop(cur.size - MAX_LINES + 1) + line else cur + line
        }
        val f = file ?: return
        val stack = t?.stackTraceToString()
        io.execute {
            runCatching {
                if (f.length() > MAX_FILE) {
                    val old = File(f.parentFile, "zsync.1.log")
                    old.delete(); f.renameTo(old)
                }
                FileWriter(f, true).use { w ->
                    w.append(format(line)).append('\n')
                    if (stack != null) w.append(stack).append('\n')
                }
            }
        }
    }

    fun format(l: Line): String = "${fmt.format(Date(l.time))} ${l.level} [${l.tag}] ${l.msg}"

    /** Both log files, oldest first, for export. */
    fun files(): List<File> {
        val f = file ?: return emptyList()
        return listOf(File(f.parentFile, "zsync.1.log"), f).filter { it.exists() }
    }

    fun clearUi() { _lines.value = emptyList() }

    /** Waits until queued lines are on disk. */
    fun flush() {
        runCatching { io.submit {}.get(3, java.util.concurrent.TimeUnit.SECONDS) }
    }

    /** Synchronous write for the crash handler, where the executor may never run again. */
    fun crash(t: Throwable) {
        val f = file ?: return
        runCatching {
            FileWriter(f, true).use { w ->
                w.append(format(Line(System.currentTimeMillis(), 'E', "crash", "未捕获异常 ${Thread.currentThread().name}"))).append('\n')
                w.append(t.stackTraceToString()).append('\n')
            }
        }
    }
}
