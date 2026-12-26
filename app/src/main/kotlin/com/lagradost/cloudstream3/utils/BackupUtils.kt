package com.lagradost.cloudstream3.utils

import android.app.Activity
import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.WorkerThread
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.fragment.app.FragmentActivity
import androidx.preference.PreferenceManager
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getActivity
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.plugins.PLUGINS_KEY
import com.lagradost.cloudstream3.plugins.PLUGINS_KEY_LOCAL
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.plugins.RepositoryManager
import com.lagradost.cloudstream3.ui.settings.extensions.REPOSITORIES_KEY
import com.lagradost.cloudstream3.ui.settings.extensions.RepositoryData
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.syncproviders.AccountManager
import com.lagradost.cloudstream3.syncproviders.providers.AniListApi.Companion.ANILIST_CACHED_LIST
import com.lagradost.cloudstream3.syncproviders.providers.MALApi.Companion.MAL_CACHED_LIST
import com.lagradost.cloudstream3.syncproviders.providers.KitsuApi.Companion.KITSU_CACHED_LIST
import com.lagradost.cloudstream3.ui.settings.SettingsFragmentScreen.launchSafe
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.Coroutines.main
import com.lagradost.cloudstream3.utils.DataStore.getDefaultSharedPrefs
import com.lagradost.cloudstream3.utils.DataStore.getSharedPrefs
import com.lagradost.cloudstream3.utils.UIHelper.checkWrite
import com.lagradost.cloudstream3.utils.UIHelper.requestRW
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager.setupStream
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import com.lagradost.cloudstream3.utils.downloader.DownloadQueueManager.QUEUE_KEY
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager.KEY_DOWNLOAD_INFO
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager.KEY_RESUME_IN_QUEUE
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager.KEY_RESUME_PACKAGES
import com.lagradost.desktop.platform.AppRestart
import com.lagradost.desktop.platform.PrefsBackup
import com.lagradost.desktop.runtime.SharedPreferencesImpl
import com.lagradost.safefile.MediaFileContentType
import com.lagradost.safefile.SafeFile
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.internal.closeQuietly
import android.util.Log
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.IOException
import java.io.OutputStream
import java.util.Collections
import java.io.PrintWriter
import java.lang.System.currentTimeMillis
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object BackupUtils {

    /**
     * desktop: key inside the datastore part of a backup file that holds the installed extensions (a JSON list of [BackupPlugin]).
     * The extensions themselves and their local paths are not in a backup, only what is needed to download them again.
     * The Android app ignores the key (it only writes it to its preferences), so backups stay readable there.
     */
    private const val BACKUP_PLUGINS_KEY = "DESKTOP_BACKUP_PLUGINS"

    /** An installed online extension: [internalName] and the [url] its .cs3 file was downloaded from */
    @Serializable
    data class BackupPlugin(
        @JsonProperty("internalName") @SerialName("internalName") val internalName: String,
        @JsonProperty("url") @SerialName("url") val url: String,
    )

    /**
     * No sensitive or breaking data in the backup
     */
    private val nonTransferableKeys = listOf(
        ANILIST_CACHED_LIST,
        MAL_CACHED_LIST,
        KITSU_CACHED_LIST,

        // The plugins themselves are not backed up
        PLUGINS_KEY,
        PLUGINS_KEY_LOCAL,

        AccountManager.ACCOUNT_TOKEN,
        AccountManager.ACCOUNT_IDS,

        // TODO proper getter for string res keys to ensure that they are updated
        "biometric_key", // can lock down users if backup is shared on a incompatible device
        "nginx_user", // Nginx user key

        // No access rights after restore data from backup
        "download_path_key",
        "download_path_key_visual",
        "backup_path_key",
        "backup_dir_path_key",

        // When sharing backup we do not want to transfer what is essentially the password
        // Note that this is deprecated, and can be removed after all tokens have expired
        "anilist_token",
        "anilist_user",
        "mal_user",
        "mal_token",
        "mal_refresh_token",
        "mal_unixtime",
        "open_subtitles_user",
        "subdl_user",
        "simkl_token",


        // Downloads can not be restored from backups.
        // The download path URI can not be transferred.
        // In the future we may potentially write metadata to files in the download directory
        // and make it possible to restore download folders using that metadata.
        DOWNLOAD_EPISODE_CACHE_BACKUP,
        DOWNLOAD_EPISODE_CACHE,

        // Download headers are unintuitively used in the resume watching system.
        // We can therefore not prune download headers in backups.
        // DOWNLOAD_HEADER_CACHE_BACKUP,
        // DOWNLOAD_HEADER_CACHE,


        // This may overwrite valid local data with invalid data
        KEY_DOWNLOAD_INFO,

        // Prevent backups from automatically starting downloads
        KEY_RESUME_IN_QUEUE,
        KEY_RESUME_PACKAGES,
        QUEUE_KEY,

        // Prevent automatic plugin download after restoring backup
        "auto_download_plugins_key2",
        // desktop (Boba security): a backup must not switch automatic extension/app updates or the CDN proxy on,
        // and must not plant "prebuilt" repositories the restore summary does not list
        "auto_update_plugins",
        "auto_update",
        "jsdelivr_proxy_key",
        "PREBUILT_REPOSITORIES",
        // desktop (Boba security): download headers can carry Cookie/Authorization for the resume system
        "download_header_cache",

        // desktop: not a preference, the list of installed extensions travels in the backup under this key and is read on restore
        BACKUP_PLUGINS_KEY,

        // desktop: device-local security controls, executable paths, and binary verification hashes
        "desktop_extension_isolation",
        "desktop_sandbox_fallback_in_app",
        "desktop_isolation_in_app_v2",
        "desktop_extension_sandbox",
        "desktop_extension_sandbox_trusted",
        "external_mpv_path_key",
        "desktop_torrent_sha256",

        // desktop (Boba security): secrets and sign-in state never travel in a backup file, in either direction.
        // A backup is plain text and gets shared; whoever reads it must not get accounts with it. The user signs in
        // again on the new PC instead. (Client IDs are in the same folder as the client secrets, so both stay.)
        "sign_in_clients", // AniList / MyAnimeList / Simkl client ID + client secret
        "oauth_payload", // OAuth state/payload of the sync services
        "mal_oauth_", // MAL OAuth request id, code verifier, redirect
        "auth_tokens",
        "auth_ids",
        "data_store_helper", // profile data, including profile PINs

        // desktop (Boba security): add-on and playlist configuration commonly carries keys in the address itself
        // (Stremio/debrid configuration URLs, Xtream user name + password in the playlist address)
        "desktop_stremio_addons",
        "desktop_iptv_playlists",

        // desktop (Boba security): a backup must not turn torrents on. That choice belongs to the torrent notice
        // (peers see your IP address), which a restore must not walk around. Port/cache settings may travel.
        "desktop_torrent_enabled",
        "desktop_torrent_version",

        // desktop (Boba security): which sources a kids profile may use is a grown-up's safety choice on this PC;
        // a restored backup must not widen it
        "desktop_kids_profiles",
    )

    /** desktop: security preference prefixes that must never be exported or restored */
    private val nonTransferablePrefixes = listOf(
        "desktop_extension_isolation",
        "desktop_sandbox_",
        "desktop_isolation_",
        "desktop_extension_sandbox",
        "sign_in_clients",
        "oauth_payload",
        "auth_",
        "desktop_stremio_addons",
        "desktop_iptv_playlists",
    )

    /**
     * desktop (Boba security): key names that say "secret" in one of their parts, wherever an extension or a future
     * feature stored them ("anilist_token", "sign_in_clients/MAL_SECRET", "some_api_key", ...). Matched per part so
     * ordinary keys that merely contain the letters ("author_filter", "user_pinned_providers") still travel.
     */
    private val sensitiveKeyParts = setOf(
        "token", "secret", "password", "passwd", "credential", "credentials",
        "apikey", "oauth", "cookie", "cookies", "session", "pin",
    )

    private fun String.hasSensitiveKeyPart(): Boolean {
        val parts = lowercase().split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }
        if (parts.any { it in sensitiveKeyParts }) return true
        // "api_key" / "client_secret" / "access_token" as two parts, and glued forms like "apitoken"
        val joined = parts.joinToString("")
        return listOf("apikey", "clientsecret", "accesstoken", "refreshtoken", "privatekey", "sessionid")
            .any { it in joined }
    }

    /**
     * desktop (Boba security): a value that carries a secret inside it, under an innocent key name: an address with
     * a user name/password or a key in its query ("...?username=..&password=..", "...?api_key=.."), or JSON with a
     * token/secret/password field. Such values are left out of backups and ignored on restore.
     */
    private val sensitiveValue = Regex(
        """(?i)(://[^/\s:@]+:[^/\s:@]+@)|([?&](password|passwd|api_?key|access_?token|refresh_?token|token|secret|auth)=)|("(token|secret|password|passwd|api_?key|access_?token|refresh_?token|client_?secret|cookie|authorization)"\s*:)"""
    )

    /**
     * desktop (Boba security): backups are an allowlist, not a denylist. Only keys the app itself defines as
     * settings/library data travel; an unknown key (an extension's own storage, a future feature, a foreign
     * backup's invention) stays behind, because unknown storage is exactly where secrets hide. The denylist and
     * the secret heuristics above still run first as a second layer.
     */
    private val transferableExactKeys = setOf(
        REPOSITORIES_KEY,
        // library / watch state (DataStoreHelper and friends)
        "video_pos_dur", "video_watch_state", "result_watch_state", "result_watch_state_data",
        "result_subscribed_state_data", "result_favorites_state_data", "result_resume_watching_2",
        "result_resume_watching", "result_resume_watching_migrated", "result_episode", "result_season",
        "result_dub", "result_sort", "user_pinned_providers", "home_api_used", "user_custom_sites",
        "video_player_alpha_key", "search_pref_providers", "search_pref_tags", "home_pref_homepage",
        "home_bookmarked_last_list", "playback_speed", "resize_mode", "library_sorting_mode",
        "results_sorting_mode", "duration_mode", "subs_auto_download", "last_opened", "last_click_action",
        // settings whose key does not end in _key (donottranslate-strings.xml)
        "app_locale", "search_providers_list", "search_type_list", "fast_forward_button_time",
        "prefer_limit_show_player_info", "show_name", "show_resolution", "show_media_info",
        "prefer_title_limit", "enable_skip_op_from_database", "battery_optimisation",
        // desktop look/behaviour, and torrent settings that are not the on/off consent
        "desktop_accent_color", "desktop_button_color", "desktop_explore_compact", "desktop_explore_language",
        "desktop_explore_scope", "desktop_gfx_renderer", "desktop_home_mix", "desktop_home_plugin",
        "desktop_library_kind", "desktop_player_audio_lang", "desktop_player_shortcuts",
        "desktop_player_volume", "desktop_prefer_last_source", "desktop_source_sort",
        "desktop_start_profile", "desktop_sub_autosync", "desktop_theme_mode",
        "desktop_torrent_port", "desktop_torrent_cache_mb", "desktop_torrent_encrypt",
        "desktop_torrent_peer_port",
    )

    private val transferableKeyPrefixes = listOf(
        "desktop_look_", // desktop appearance choices
    )

    /** Account-scoped library keys are stored as "<account index>/<key>" */
    private val accountScopedKey = Regex("""^(\d+)/(.+)$""")

    private fun String.isAllowlisted(): Boolean {
        if (this in transferableExactKeys) return true
        if (transferableKeyPrefixes.any { startsWith(it) }) return true
        // app settings follow the *_key convention (donottranslate-strings.xml); the sensitive ones
        // (paths, biometric, external player, auto-download, CDN proxy) are denylisted above
        if (endsWith("_key") || endsWith("_key2") || endsWith("_key_visual")) return true
        val inner = accountScopedKey.matchEntire(this)?.groupValues?.get(2) ?: return false
        return inner in transferableExactKeys ||
            inner.startsWith("result_") || inner.startsWith("video_") ||
            inner.startsWith("search_pref_") || inner.startsWith("home_")
    }

    /** false if key should not be contained in backup */
    internal fun String.isTransferable(): Boolean {
        return !nonTransferableKeys.any { this.contains(it) } &&
            !nonTransferablePrefixes.any { this.startsWith(it) } &&
            !hasSensitiveKeyPart() &&
            isAllowlisted()
    }

    /** false if this entry should not be contained in a backup (key name or the value itself gives it away) */
    internal fun isTransferable(key: String, value: Any?): Boolean {
        if (!key.isTransferable()) return false
        return when (value) {
            is String -> !sensitiveValue.containsMatchIn(value)
            is Set<*> -> value.none { it is String && sensitiveValue.containsMatchIn(it) }
            else -> true
        }
    }

    private var restoreFileSelector: ActivityResultLauncher<Array<String>>? = null

    // Kinda hack, but I couldn't think of a better way
    @Serializable
    data class BackupVars(
        @JsonProperty("_Bool") @SerialName("_Bool") val bool: Map<String, Boolean>?,
        @JsonProperty("_Int") @SerialName("_Int") val int: Map<String, Int>?,
        @JsonProperty("_String") @SerialName("_String") val string: Map<String, String>?,
        @JsonProperty("_Float") @SerialName("_Float") val float: Map<String, Float>?,
        @JsonProperty("_Long") @SerialName("_Long") val long: Map<String, Long>?,
        @JsonProperty("_StringSet") @SerialName("_StringSet") val stringSet: Map<String, Set<String>?>?,
    )

    @Serializable
    data class BackupFile(
        @JsonProperty("datastore") @SerialName("datastore") val datastore: BackupVars,
        @JsonProperty("settings") @SerialName("settings") val settings: BackupVars,
    )

    @Suppress("UNCHECKED_CAST")
    internal fun getBackup(context: Context): BackupFile {
        val allData = context.getSharedPrefs().all.filter { isTransferable(it.key, it.value) }
        val allSettings = context.getDefaultSharedPrefs().all.filter { isTransferable(it.key, it.value) }

        // desktop: which extensions are installed (restoring downloads them again, see reinstallPlugins)
        val installedPlugins = PluginManager.getPluginsOnline()
            .filter { it.isOnline && !it.url.isNullOrBlank() }
            .map { BackupPlugin(it.internalName, it.url!!) }
            .distinctBy { it.url }
        val pluginEntry = if (installedPlugins.isEmpty()) emptyMap() else mapOf(BACKUP_PLUGINS_KEY to installedPlugins.toJson())

        val allDataSorted = BackupVars(
            allData.filter { it.value is Boolean } as? Map<String, Boolean>,
            allData.filter { it.value is Int } as? Map<String, Int>,
            (allData.filter { it.value is String } as? Map<String, String>)?.plus(pluginEntry),
            allData.filter { it.value is Float } as? Map<String, Float>,
            allData.filter { it.value is Long } as? Map<String, Long>,
            allData.filter { it.value as? Set<String> != null } as? Map<String, Set<String>>,
        )

        val allSettingsSorted = BackupVars(
            allSettings.filter { it.value is Boolean } as? Map<String, Boolean>,
            allSettings.filter { it.value is Int } as? Map<String, Int>,
            allSettings.filter { it.value is String } as? Map<String, String>,
            allSettings.filter { it.value is Float } as? Map<String, Float>,
            allSettings.filter { it.value is Long } as? Map<String, Long>,
            allSettings.filter { it.value as? Set<String> != null } as? Map<String, Set<String>>,
        )

        return BackupFile(
            allDataSorted,
            allSettingsSorted,
        )
    }

    /** Restoring a backup file is the user's own bulk change: the guard against sync wipes (WipeGuard) holds nothing back in it */
    @WorkerThread
    fun restore(
        context: Context?,
        backupFile: BackupFile,
        restoreSettings: Boolean,
        restoreDataStore: Boolean,
    ) {
        com.lagradost.desktop.runtime.WipeGuard.allow { restoreNow(context, backupFile, restoreSettings, restoreDataStore) }
    }

    @WorkerThread
    private fun restoreNow(
        context: Context?,
        backupFile: BackupFile,
        restoreSettings: Boolean,
        restoreDataStore: Boolean,
    ) {
        if (context == null) return
        if (restoreSettings) {
            context.restoreMap(backupFile.settings.bool, true)
            context.restoreMap(backupFile.settings.int, true)
            context.restoreMap(backupFile.settings.string, true)
            context.restoreMap(backupFile.settings.float, true)
            context.restoreMap(backupFile.settings.long, true)
            context.restoreMap(backupFile.settings.stringSet, true)
        }

        if (restoreDataStore) {
            context.restoreMap(backupFile.datastore.bool)
            context.restoreMap(backupFile.datastore.int)
            context.restoreMap(backupFile.datastore.string)
            context.restoreMap(backupFile.datastore.float)
            context.restoreMap(backupFile.datastore.long)
            context.restoreMap(backupFile.datastore.stringSet)
        }

        // Make sure the library is fresh
        for (api in AccountManager.syncApis) {
            api.requireLibraryRefresh = true
        }
    }

    fun backup(context: Context?) = ioSafe { writeBackup(context) }

    /**
     * Writes a backup file now, on the calling thread; false when none was written. Erase everything (Settings) waits for it and does not erase after a
     * failed backup: failures were only a toast, and the erase went ahead without the copy the user had asked for.
     */
    fun writeBackup(context: Context?): Boolean {
        if (context == null) return false
        var fileStream: OutputStream? = null
        var printStream: PrintWriter? = null

        try {
            if (!context.checkWrite()) {
                toast(context.getString(R.string.backup_failed))
                context.getActivity()?.requestRW()
                return false
            }

            val date = SimpleDateFormat("yyyy_MM_dd_HH_mm", Locale.getDefault()).format(
                Date(currentTimeMillis())
            )
            val displayName = "CS3_Backup_${date}"
            val backupFile = getBackup(context)
            val stream = setupBackupStream(context, displayName)

            fileStream = stream.openNew()
            printStream = PrintWriter(fileStream)
            printStream.print(backupFile.toJson())
            printStream.flush()
            // a PrintWriter keeps write errors to itself (a full disk still said "Backup saved" for a cut-off file)
            if (printStream.checkError()) throw IOException("the backup file could not be written completely")
            toast(
                "Backup saved as $displayName.txt" +
                    (getCurrentBackupDir(context).first?.filePath()?.let { " in $it" } ?: "")
            )
            return true
        } catch (e: Exception) {
            logError(e)
            try {
                toast("The backup could not be saved: " + plainFileError(e, restoring = false))
            } catch (e: Exception) {
                logError(e)
            }
        } finally {
            printStream?.closeQuietly()
            fileStream?.closeQuietly()
        }
        return false
    }

    @Throws(IOException::class)
    private fun setupBackupStream(
        context: Context,
        name: String,
        ext: String = "txt"
    ): DownloadObjects.StreamData {
        return setupStream(
            baseFile = getCurrentBackupDir(context).first ?: getDefaultBackupDir(context)
            ?: throw IOException("Bad config"),
            name,
            folder = null,
            extension = ext,
            tryResume = false,
        )
    }

    /**
     * desktop (Boba security): the largest backup file that is read at all. A real backup is a few MB of JSON;
     * reading an unbounded file into memory could take the whole app down on a 4 GB PC.
     */
    internal const val MAX_BACKUP_BYTES = 32 * 1024 * 1024

    /** Reads at most [MAX_BACKUP_BYTES] from [input]; null when the file is bigger than that */
    internal fun readBackupText(input: java.io.InputStream): String? {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        var total = 0
        input.use {
            while (true) {
                val read = it.read(buffer)
                if (read == -1) break
                total += read
                if (total > MAX_BACKUP_BYTES) return null
                out.write(buffer, 0, read)
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun BackupVars.allEntries(): List<Pair<String, Any?>> =
        listOfNotNull(bool, int, string, float, long, stringSet)
            .flatMap { map -> map.entries.map { it.key to it.value } }

    /**
     * desktop (Boba security): what restoring this backup would do, in plain words, shown before anything is
     * written. Secrets/security entries inside the file are counted as ignored, never applied.
     */
    internal fun restoreSummary(backupFile: BackupFile): String {
        val entries = backupFile.datastore.allEntries() + backupFile.settings.allEntries()
        val applied = entries.count { (key, value) -> key != BACKUP_PLUGINS_KEY && isTransferable(key, value) }
        val ignored = entries.count { (key, value) -> key != BACKUP_PLUGINS_KEY && !isTransferable(key, value) }

        val repositories = backupFile.datastore.string?.get(REPOSITORIES_KEY)
            ?.let { runCatching { parseJson<Array<RepositoryData>>(it).toList() }.getOrNull() }
            ?: emptyList()
        val keptRepos = repositories.filter { RepositoryManager.isSecureRepositoryUrl(it.url) }
        val extensions = backupFile.installedPlugins()
        val torrentAskedOn = backupFile.settings.bool?.get("desktop_torrent_enabled") == true ||
            backupFile.datastore.bool?.get("desktop_torrent_enabled") == true

        fun <T> List<T>.shown(limit: Int, format: (T) -> String): String =
            take(limit).joinToString("\n") { "  - " + format(it) } +
                if (size > limit) "\n  - and ${size - limit} more" else ""

        return buildString {
            append("Restoring replaces your current settings and library data with what is in this file, ")
            append("downloads the extensions below again, and restarts the app. ")
            append("A copy of your current data is kept first, so you can go back.\n\n")
            append("Settings and data entries: $applied\n")
            if (ignored > 0) {
                append("Ignored entries: $ignored (sign-in secrets, security settings and the like are never restored)\n")
            }
            append("\nRepositories: ${keptRepos.size}")
            if (repositories.size > keptRepos.size) {
                append(" (${repositories.size - keptRepos.size} refused: not an https address)")
            }
            if (keptRepos.isNotEmpty()) append("\n").append(keptRepos.shown(8) { "${it.name} - ${it.url}" })
            append("\n\nExtensions to download again: ${extensions.size}")
            if (extensions.isNotEmpty()) append("\n").append(extensions.shown(12) { it.internalName })
            append("\nExtensions whose repository gives no file hash are not downloaded again; install those by hand from Extensions if you trust the repository.")
            append("\n\nTorrents: ")
            if (torrentAskedOn) {
                append("this backup asks to turn torrents ON. That is ignored: torrents stay as they are now. ")
                append("Turn them on yourself in Settings if you want them, after reading the notice there (peers can see your IP address).")
            } else {
                append("unchanged. A backup cannot turn torrents on or off.")
            }
            append("\n\nOnly restore a backup you trust: its repositories offer extensions, and extensions run code in this app.")
            append("\n\nNothing has been changed yet. Cancel leaves everything as it is.")
        }
    }

    /**
     * Reads the backup file at [uri], shows what restoring it would do, and restores it only after the user
     * confirms. Shared by the file picker and the dev server; neither can skip the confirmation.
     */
    fun restoreFromUri(activity: FragmentActivity, uri: Uri) = ioSafe {
        try {
            val input = activity.contentResolver.openInputStream(uri)
                ?: return@ioSafe

            val text = readBackupText(input) ?: run {
                toast("That file is too large to be a backup (over ${MAX_BACKUP_BYTES / (1024 * 1024)} MB). Nothing was restored.")
                return@ioSafe
            }
            val restoredValue = parseJson<BackupFile>(text)

            // desktop (Boba security): summary first, explicit confirmation, then (and only then) write anything.
            // Enter does not press Restore: a stray keypress must not replace the user's data.
            com.lagradost.desktop.ui.fluent.Overlays.show(
                com.lagradost.desktop.ui.fluent.Overlays.Dialog(
                    title = "Restore this backup?",
                    primary = "Restore",
                    close = "Cancel",
                    width = 560.dp,
                    enterPresses = false,
                    onPrimary = { ioSafe { restoreConfirmed(activity, restoredValue) } },
                ) {
                    com.lagradost.desktop.ui.fluent.FText(
                        restoreSummary(restoredValue),
                        color = com.lagradost.desktop.ui.fluent.Fluent.colors.textSecondary,
                        translate = false,
                    )
                }
            )
        } catch (e: Exception) {
            logError(e)
            toast("The backup could not be restored: " + plainFileError(e, restoring = true))
        }
    }

    /** The restore itself, after the user confirmed the summary in [restoreFromUri] */
    private suspend fun restoreConfirmed(activity: FragmentActivity, restoredValue: BackupFile) {
        try {
            // desktop: a copy of the current data to go back to, taken before it is replaced
            PrefsBackup.snapshotNow("before restoring a backup file")
            restore(
                activity,
                restoredValue,
                restoreSettings = true,
                restoreDataStore = true,
            )
            // desktop: recreate() does nothing here and the open screens (theme, look, lists) keep what they read at start-up,
            // so the restored values only show after a start; saving anything from those screens would also write the old values back.
            // The writes are asked for later by apply(): put them on disk before the app goes down and comes back.
            SharedPreferencesImpl.flushAll()

            // desktop: the extensions of the backup are downloaded again from the (just restored) repositories before the restart,
            // which then loads them like any other start does
            val wanted = restoredValue.installedPlugins()
            var summary = "Backup restored."
            if (wanted.isNotEmpty()) {
                toast("Backup restored. Downloading ${wanted.size} extensions...")
                val failed = reinstallPlugins(activity, wanted)
                summary += if (failed == 0) " ${wanted.size} extensions installed."
                else " ${wanted.size - failed} of ${wanted.size} extensions installed, the others can be installed from Extensions."
            }
            toast("$summary CloudStream is restarting to apply it.")
            // long enough to read the message before the window goes away
            kotlinx.coroutines.delay(if (wanted.isEmpty()) 1500 else 3000)
            AppRestart.request()
        } catch (e: Exception) {
            logError(e)
            toast("The backup could not be restored: " + plainFileError(e, restoring = true))
        }
    }

    private fun BackupFile.installedPlugins(): List<BackupPlugin> =
        datastore.string?.get(BACKUP_PLUGINS_KEY)
            ?.let { runCatching { parseJson<Array<BackupPlugin>>(it).toList() }.getOrNull() }
            ?: emptyList()

    /**
     * Downloads the [wanted] extensions from the repositories (the restored ones and the built-in ones) that are not installed yet.
     * They are only saved, not loaded: the app restarts right after and loads everything saved.
     * @return how many could not be installed (not offered by any repository any more, or the download failed)
     */
    private suspend fun reinstallPlugins(activity: Activity, wanted: List<BackupPlugin>): Int {
        val repositories = (RepositoryManager.getRepositories() + RepositoryManager.PREBUILT_REPOSITORIES).distinctBy { it.url }
        val offered = repositories.amap { RepositoryManager.getRepoPlugins(it) ?: emptyList() }.flatten()
        val gate = Semaphore(4)
        val failed = Collections.synchronizedList(ArrayList<String>())

        wanted.distinctBy { it.url }.amap { plugin ->
            gate.withPermit {
                // the same download address first, then the same name (a repository can move its files)
                val found = offered.firstOrNull { it.plugin.url == plugin.url }
                    ?: offered.firstOrNull { it.plugin.internalName == plugin.internalName }
                if (found == null) {
                    failed.add(plugin.internalName)
                    return@withPermit
                }
                val site = found.plugin
                if (PluginManager.getPluginPath(activity, site.internalName, found.repositoryData.url).exists()) return@withPermit
                // one more try, the connection can drop while fifty files are fetched
                // desktop (Boba security): the restore confirmation approved the listed extensions, not unchecked
                // code: without a file hash from the repository nothing is downloaded again on its own
                val ok = (1..2).any {
                    PluginManager.downloadPlugin(activity, site.url, site.fileHash, site.internalName, found.repositoryData.url, false, requireHash = true)
                }
                if (!ok) failed.add(plugin.internalName)
            }
        }
        if (failed.isNotEmpty()) Log.w("BackupUtils", "extensions that could not be installed again: ${failed.joinToString()}")
        return failed.size
    }

    /**
     * desktop: CommonActivity.showToast gives the toast an Android layout as its view, which the desktop toast never shows (nothing appears),
     * so the messages of backing up and restoring go to the desktop toast host directly.
     */
    private fun toast(text: String) = com.lagradost.desktop.ui.Toasts.show(text, true)

    /** Why a backup file could not be written or read, in plain words (it was the bare exception: "Error backing up java.nio.file.AccessDeniedException: ...") */
    private fun plainFileError(e: Throwable, restoring: Boolean): String {
        val m = (e.message ?: "").lowercase()
        return when {
            e is java.nio.file.AccessDeniedException || "access is denied" in m || "permission" in m -> "this PC does not allow the app to use that folder. Pick another backup folder in Settings."
            "not enough space" in m || "no space" in m || "disk full" in m -> "the disk is full."
            e is java.io.FileNotFoundException || e is java.nio.file.NoSuchFileException -> if (restoring) "the file could not be found." else "the backup folder does not exist any more. Pick another one in Settings."
            restoring && (e is com.fasterxml.jackson.core.JsonProcessingException || "json" in m || "token" in m) -> "this file is not a CloudStream backup, or it is damaged."
            else -> e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
        }
    }

    fun FragmentActivity.setUpBackup() {
        try {
            restoreFileSelector =
                registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
                    if (uri == null) return@registerForActivityResult
                    restoreFromUri(this, uri)
                }
        } catch (e: Exception) {
            logError(e)
        }
    }

    fun Activity.restorePrompt() {
        runOnUiThread {
            restoreFileSelector?.launchSafe(
                arrayOf(
                    "text/plain",
                    "text/str",
                    "text/x-unknown",
                    "application/json",
                    "unknown/unknown",
                    "content/unknown",
                    "application/octet-stream",
                )
            )
        }
    }

    private fun <T> Context.restoreMap(
        map: Map<String, T>?,
        isEditingAppSettings: Boolean = false,
    ) {
        val editor = DataStore.editor(this, isEditingAppSettings)
        map?.forEach {
            if (isTransferable(it.key, it.value)) {
                // desktop (Boba security): repositories from a backup follow the same rule as everywhere else:
                // https only (http on this PC excepted). An http repository in an old or foreign backup is dropped,
                // not planted for the automatic updater to fetch code from.
                val value = if (it.key == REPOSITORIES_KEY && it.value is String) {
                    val repos = runCatching { parseJson<Array<RepositoryData>>(it.value as String) }.getOrNull()
                    if (repos == null) return@forEach
                    val kept = repos.filter { repo -> RepositoryManager.isSecureRepositoryUrl(repo.url) }
                    if (kept.size != repos.size) {
                        Log.w("BackupUtils", "Restore dropped ${repos.size - kept.size} repository address(es) that are not https")
                    }
                    kept.toJson()
                } else it.value
                editor.setKeyRaw(it.key, value)
            }
        }
        editor.apply()
    }

    /**
     * Copy of [com.lagradost.cloudstream3.utils.downloader.DownloadFileManagement.getDefaultDir],
     * modified for backup-specific paths.
     */
    fun getDefaultBackupDir(context: Context): SafeFile? {
        return SafeFile.fromMedia(context, MediaFileContentType.Downloads)
    }

    /**
     * Copy of [com.lagradost.cloudstream3.utils.downloader.DownloadFileManagement.getBasePath],
     * modified for backup-specific paths.
     */
    fun getCurrentBackupDir(context: Context): Pair<SafeFile?, String?> {
        val settingsManager = PreferenceManager.getDefaultSharedPreferences(context)
        val basePathSetting =
            settingsManager.getString(context.getString(R.string.backup_path_key), null)
        return baseBackupPathToFile(context, basePathSetting) to basePathSetting
    }

    /**
     * Copy of [com.lagradost.cloudstream3.utils.downloader.DownloadFileManagement.basePathToFile],
     * modified for backup-specific paths.
     */
    private fun baseBackupPathToFile(context: Context, path: String?): SafeFile? {
        return when {
            path.isNullOrBlank() -> getDefaultBackupDir(context)
            path.startsWith("content://") -> SafeFile.fromUri(context, path.toUri())
            else -> SafeFile.fromFilePath(context, path)
        }
    }
}
