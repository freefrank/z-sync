package com.z63.sync

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import com.z63.sync.data.DestinationWriter
import com.z63.sync.data.HistoryDb
import com.z63.sync.data.Identity
import com.z63.sync.ble.NikonBle
import com.z63.sync.data.SettingsRepo
import com.z63.sync.sync.LogBook
import com.z63.sync.sync.LogUploader
import com.z63.sync.sync.SyncEngine

class App : Application() {
    lateinit var settings: SettingsRepo; private set
    lateinit var history: HistoryDb; private set
    lateinit var writer: DestinationWriter; private set
    val identity: Identity by lazy { Identity(this) }
    val identityName: String get() = identity.name
    val ble: NikonBle by lazy { NikonBle(this) }
    val engine: SyncEngine by lazy { SyncEngine(this, settings, history, writer, identity, ble) }
    val remote: com.z63.sync.sync.Remote by lazy { com.z63.sync.sync.Remote(engine) }
    val bt: com.z63.sync.sync.BtTransfer by lazy {
        com.z63.sync.sync.BtTransfer(
            this, settings, history, writer, ble,
            wifiBusy = { engine.state.value.connections > 0 },
            onSaved = { engine.recordExternal(it) },
        )
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        settings = SettingsRepo(this)
        history = HistoryDb(this)
        writer = DestinationWriter(this)
        LogBook.init(this)
        LogUploader.installCrashHandler()
        LogUploader.onAppStart()
        Thread { LogBook.i("lssec", "LsSec：" + com.z63.sync.ble.LsSec.probe()) }.start()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CH_SERVICE, "同步服务", NotificationManager.IMPORTANCE_LOW).apply {
                description = "后台常驻与传输进度"
                setShowBadge(false)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_ALERT, "同步提醒", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "需要操作（配对码、连接失败）"
            }
        )
    }

    companion object {
        const val CH_SERVICE = "service"
        const val CH_ALERT = "alert"
        lateinit var instance: App; private set
    }
}
