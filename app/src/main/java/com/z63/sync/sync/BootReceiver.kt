package com.z63.sync.sync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.z63.sync.App
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Restarts the watcher after reboot or app update when the user enabled it. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (App.instance.settings.current().startOnBoot) SyncService.start(context, SyncService.ACTION_WATCH)
            } catch (t: Throwable) {
                LogBook.e("boot", "自启动失败", t)
            } finally {
                pending.finish()
            }
        }
    }
}
