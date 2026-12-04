package com.z63.sync.sync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.z63.sync.App
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Restarts the watcher after reboot when the user enabled it, and after an app update that interrupted a running sync. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val interrupted = SyncService.wanted(context).takeIf { intent.action == Intent.ACTION_MY_PACKAGE_REPLACED }
                when {
                    interrupted != null -> SyncService.start(context, interrupted)
                    App.instance.settings.current().startOnBoot -> SyncService.start(context, SyncService.ACTION_WATCH)
                }
            } catch (t: Throwable) {
                LogBook.e("boot", "自启动失败", t)
            } finally {
                pending.finish()
            }
        }
    }
}
