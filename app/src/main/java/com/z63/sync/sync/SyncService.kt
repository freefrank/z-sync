package com.z63.sync.sync

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.PowerManager
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.z63.sync.App
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Foreground service that hosts [SyncEngine]. It is sticky, independent of the activity
 * (stopWithTask=false), and holds wake + Wi-Fi locks while the user's keep-alive option is on.
 */
class SyncService : LifecycleService() {
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var started = false

    override fun onCreate() {
        super.onCreate()
        LogBook.i("service", "onCreate")
        val engine = App.instance.engine
        startInForeground(engine.state.value)
        // The system re-creates a killed sticky service but does not always deliver
        // onStartCommand afterwards; resume from the persisted intent instead of relying on it.
        when (wanted(this)) {
            ACTION_WATCH -> { LogBook.i("service", "恢复上次未停止的常驻同步"); engine.start(watch = true); started = true }
            ACTION_ONCE -> { engine.start(watch = false); started = true }
        }
        lifecycleScope.launch {
            var last = 0L
            engine.state.collect { s ->
                val now = System.currentTimeMillis()
                if (now - last > 900 || s.phase != Phase.TRANSFERRING) {
                    last = now
                    Notifier.update(this@SyncService, s)
                }
                if (!s.running && started) {
                    // Engine finished a one-shot sync: drop locks and leave.
                    setWanted(this@SyncService, null)
                    releaseLocks()
                    stopForeground(STOP_FOREGROUND_DETACH)
                    stopSelf()
                }
            }
        }
        lifecycleScope.launch {
            // Hold locks only while a camera session is open, so an absent camera costs no battery.
            val connected = engine.state.map { it.connections > 0 }.distinctUntilChanged()
            val keep = App.instance.settings.flow.map { it.keepAliveWakeLock }.distinctUntilChanged()
            combine(connected, keep) { c, k -> c && k }.distinctUntilChanged().collect { on ->
                if (on) acquireLocks() else releaseLocks()
            }
        }
        lifecycleScope.launch {
            // Bluetooth background receive runs alongside resident sync when the user enabled it.
            val watching = engine.state.map { it.running && it.watch }.distinctUntilChanged()
            val bt = App.instance.settings.flow.map { it.btBackground }.distinctUntilChanged()
            combine(watching, bt) { w, b -> w && b }.distinctUntilChanged().collect { on ->
                if (on) App.instance.bt.start() else App.instance.bt.stop()
            }
        }
    }

    private fun startInForeground(s: SyncState) {
        val types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        startForeground(Notifier.ID_SERVICE, Notifier.service(this, s), types)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        LogBook.i("service", "onStartCommand action=${intent?.action} flags=$flags id=$startId")
        startInForeground(App.instance.engine.state.value)
        val engine = App.instance.engine
        when (intent?.action) {
            ACTION_STOP -> {
                setWanted(this, null)
                engine.stop()
                App.instance.bt.stop()
                releaseLocks()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_ONCE -> { setWanted(this, ACTION_ONCE); engine.start(watch = false) }
            ACTION_WATCH -> { setWanted(this, ACTION_WATCH); engine.start(watch = true) }
            // null intent = sticky restart after the process was killed.
            null -> when (wanted(this)) {
                ACTION_ONCE -> engine.start(watch = false)
                else -> engine.start(watch = true)
            }
        }
        started = true
        return START_STICKY
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireLocks() {
        if (wakeLock?.isHeld != true) {
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ZSync:sync").apply { setReferenceCounted(false); acquire() }
        }
        if (wifiLock?.isHeld != true) {
            @Suppress("DEPRECATION")
            wifiLock = applicationContext.getSystemService(WifiManager::class.java)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "ZSync:wifi").apply { setReferenceCounted(false); acquire() }
        }
    }

    private fun releaseLocks() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wifiLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        wifiLock = null
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Keep running when the user swipes the app away from recents.
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        App.instance.bt.stop()
        releaseLocks()
        super.onDestroy()
    }

    companion object {
        const val ACTION_WATCH = "com.z63.sync.WATCH"
        const val ACTION_ONCE = "com.z63.sync.ONCE"
        const val ACTION_STOP = "com.z63.sync.STOP"

        private fun prefs(ctx: Context) = ctx.getSharedPreferences("service", Context.MODE_PRIVATE)
        fun wanted(ctx: Context): String? = prefs(ctx).getString("want", null)
        fun setWanted(ctx: Context, action: String?) {
            prefs(ctx).edit().apply { if (action == null) remove("want") else putString("want", action) }.apply()
        }

        fun start(ctx: Context, action: String) {
            ctx.startForegroundService(Intent(ctx, SyncService::class.java).setAction(action))
        }
    }
}
