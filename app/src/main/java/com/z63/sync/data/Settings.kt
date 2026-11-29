package com.z63.sync.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/** How the phone reaches the camera. */
enum class LinkMode { AP, STA, BLE }

/** File kinds the user can pick (multi-select). */
enum class FileKind(val label: String, val extensions: Set<String>) {
    JPEG("JPEG", setOf("JPG", "JPEG")),
    HEIF("HEIF", setOf("HIF", "HEIF", "HEIC")),
    RAW("RAW", setOf("NEF", "NRW")),
    VIDEO("视频", setOf("MOV", "MP4", "NEV"));

    companion object {
        fun of(fileName: String): FileKind? {
            val ext = fileName.substringAfterLast('.', "").uppercase()
            return entries.firstOrNull { ext in it.extensions }
        }
    }
}

/** What the camera sends over Bluetooth while it is off. */
enum class BtImageSize { PREVIEW, ORIGINAL }

/** Which photos a sync run should consider. */
enum class SyncScope { NEW_ONLY, ALL }

/** Where files are written. */
sealed interface Destination {
    /** MediaStore, under the shared Pictures/<subdir> (or DCIM/<subdir>) collection. */
    data class Media(val relativeDir: String) : Destination

    /** A user-picked SAF tree (any folder, SD card, USB drive). */
    data class Tree(val uri: String, val label: String) : Destination
}

data class AppSettings(
    val mode: LinkMode = LinkMode.AP,
    val kinds: Set<FileKind> = setOf(FileKind.JPEG),
    val scope: SyncScope = SyncScope.NEW_ONLY,
    val destination: Destination = Destination.Media("Pictures/ZSync"),
    val separateByKind: Boolean = false,
    val separateByDate: Boolean = true,
    val threads: Int = 1,
    val autoWatch: Boolean = true,
    val keepAliveWakeLock: Boolean = true,
    val startOnBoot: Boolean = false,
    val apSsid: String = "",
    val apPassword: String = "",
    val staHost: String = "",
    val bleAddress: String = "",
    val bleName: String = "",
    /** Upload the log to the receiver after connection errors and crashes. */
    val logAutoUpload: Boolean = true,
    /** Receive pictures over Bluetooth after the camera is switched off ("upload while off"). */
    val btBackground: Boolean = false,
    val btSize: BtImageSize = BtImageSize.PREVIEW,
)

private val Context.store: DataStore<Preferences> by preferencesDataStore(name = "settings")

class SettingsRepo(private val ctx: Context) {
    private object K {
        val mode = stringPreferencesKey("mode")
        val kinds = stringSetPreferencesKey("kinds")
        val scope = stringPreferencesKey("scope")
        val destKind = stringPreferencesKey("dest_kind")
        val destValue = stringPreferencesKey("dest_value")
        val destLabel = stringPreferencesKey("dest_label")
        val byKind = booleanPreferencesKey("by_kind")
        val byDate = booleanPreferencesKey("by_date")
        val threads = intPreferencesKey("threads")
        val autoWatch = booleanPreferencesKey("auto_watch")
        val wakeLock = booleanPreferencesKey("wake_lock")
        val boot = booleanPreferencesKey("boot")
        val apSsid = stringPreferencesKey("ap_ssid")
        val apPass = stringPreferencesKey("ap_pass")
        val staHost = stringPreferencesKey("sta_host")
        val bleAddr = stringPreferencesKey("ble_addr")
        val bleName = stringPreferencesKey("ble_name")
        val logAuto = booleanPreferencesKey("log_auto")
        val btBackground = booleanPreferencesKey("bt_background")
        val btSize = stringPreferencesKey("bt_size")
    }

    val flow: Flow<AppSettings> = ctx.store.data.map { parse(it) }

    private fun parse(p: Preferences): AppSettings {
        val d = AppSettings()
        return AppSettings(
            mode = p[K.mode]?.let { runCatching { LinkMode.valueOf(it) }.getOrNull() } ?: d.mode,
            kinds = p[K.kinds]?.mapNotNull { runCatching { FileKind.valueOf(it) }.getOrNull() }?.toSet()
                ?: d.kinds,
            scope = p[K.scope]?.let { runCatching { SyncScope.valueOf(it) }.getOrNull() } ?: d.scope,
            destination = when (p[K.destKind]) {
                "tree" -> Destination.Tree(p[K.destValue].orEmpty(), p[K.destLabel].orEmpty())
                "media" -> Destination.Media(p[K.destValue] ?: "Pictures/ZSync")
                else -> d.destination
            },
            separateByKind = p[K.byKind] ?: d.separateByKind,
            separateByDate = p[K.byDate] ?: d.separateByDate,
            threads = (p[K.threads] ?: d.threads).coerceIn(1, 6),
            autoWatch = p[K.autoWatch] ?: d.autoWatch,
            keepAliveWakeLock = p[K.wakeLock] ?: d.keepAliveWakeLock,
            startOnBoot = p[K.boot] ?: d.startOnBoot,
            apSsid = p[K.apSsid].orEmpty(),
            apPassword = p[K.apPass].orEmpty(),
            staHost = p[K.staHost].orEmpty(),
            bleAddress = p[K.bleAddr].orEmpty(),
            bleName = p[K.bleName].orEmpty(),
            logAutoUpload = p[K.logAuto] ?: d.logAutoUpload,
            btBackground = p[K.btBackground] ?: d.btBackground,
            btSize = p[K.btSize]?.let { runCatching { BtImageSize.valueOf(it) }.getOrNull() } ?: d.btSize,
        )
    }

    suspend fun current(): AppSettings = flow.first()

    suspend fun update(block: (AppSettings) -> AppSettings) {
        ctx.store.edit { p ->
            val n = block(parse(p))
            p[K.mode] = n.mode.name
            p[K.kinds] = n.kinds.map { it.name }.toSet()
            p[K.scope] = n.scope.name
            when (val dst = n.destination) {
                is Destination.Media -> {
                    p[K.destKind] = "media"; p[K.destValue] = dst.relativeDir; p[K.destLabel] = ""
                }
                is Destination.Tree -> {
                    p[K.destKind] = "tree"; p[K.destValue] = dst.uri; p[K.destLabel] = dst.label
                }
            }
            p[K.byKind] = n.separateByKind
            p[K.byDate] = n.separateByDate
            p[K.threads] = n.threads.coerceIn(1, 6)
            p[K.autoWatch] = n.autoWatch
            p[K.wakeLock] = n.keepAliveWakeLock
            p[K.boot] = n.startOnBoot
            p[K.apSsid] = n.apSsid
            p[K.apPass] = n.apPassword
            p[K.staHost] = n.staHost
            p[K.bleAddr] = n.bleAddress
            p[K.bleName] = n.bleName
            p[K.logAuto] = n.logAutoUpload
            p[K.btBackground] = n.btBackground
            p[K.btSize] = n.btSize.name
        }
    }
}
