package com.lagradost.cloudstream3.utils

import android.app.Application
import android.content.SharedPreferences
import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.desktop.isolate.Isolation
import com.lagradost.desktop.player.ExternalPlayers
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.SharedPreferencesImpl
import com.lagradost.desktop.sandbox.PluginSandbox
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BackupUtilsTest {
    private val securityKeys = listOf(
        "desktop_extension_isolation",
        "desktop_sandbox_fallback_in_app",
        "desktop_isolation_in_app_v2",
        "desktop_extension_sandbox",
        "desktop_extension_sandbox_trusted",
        "external_mpv_path_key",
        "desktop_torrent_sha256",
    )

    private val futureSecurityKeys = listOf(
        "desktop_extension_isolation_mode",
        "desktop_sandbox_future_policy",
        "desktop_isolation_in_app_v3",
        "desktop_extension_sandbox_allowlist",
    )

    private val testTransferableKeys = listOf(
        "show_hd_key",
        "app_theme_key",
        "desktop_torrent_port",
    )

    private fun defaultPrefs(): SharedPreferences =
        PreferenceManager.getDefaultSharedPreferences(AndroidRuntime.context)

    private fun clearTestPrefs() {
        val editor = defaultPrefs().edit()
        for (key in securityKeys + futureSecurityKeys + testTransferableKeys) {
            editor.remove(key)
        }
        editor.apply()
        SharedPreferencesImpl.flushAll()
    }

    @BeforeTest
    fun setUp() {
        if (!AndroidRuntime.isInitialized) {
            AndroidRuntime.init(Files.createTempDirectory("backup-utils-test").toFile())
        }
        if (runCatching { AndroidRuntime.context }.isFailure) {
            AndroidRuntime.startApplication(Application())
        }
        clearTestPrefs()
    }

    @AfterTest
    fun tearDown() {
        clearTestPrefs()
    }

    @Test
    fun restoreIgnoresDesktopSecurityPreferencesFromUntrustedBackup() {
        val backupJson = """
            {
              "datastore": {
                "_Bool": null,
                "_Int": null,
                "_String": null,
                "_Float": null,
                "_Long": null,
                "_StringSet": null
              },
              "settings": {
                "_Bool": {
                  "desktop_extension_isolation": false,
                  "desktop_sandbox_fallback_in_app": true,
                  "desktop_extension_sandbox": false,
                  "show_hd_key": true
                },
                "_Int": {
                  "desktop_torrent_port": 8099
                },
                "_String": {
                  "desktop_extension_sandbox_trusted": "inert-untrusted-ext",
                  "external_mpv_path_key": "/tmp/inert-mpv-marker",
                  "desktop_torrent_sha256": "0000000000000000000000000000000000000000000000000000000000000000",
                  "app_theme_key": "keep-me"
                },
                "_Float": null,
                "_Long": null,
                "_StringSet": {
                  "desktop_isolation_in_app_v2": ["inert-untrusted-ext"]
                }
              }
            }
        """.trimIndent()

        val backupFile = parseJson<BackupUtils.BackupFile>(backupJson)
        val ctx = AndroidRuntime.context
        BackupUtils.restore(ctx, backupFile, restoreSettings = true, restoreDataStore = false)
        SharedPreferencesImpl.flushAll()

        assertTrue(Isolation.enabledSetting(), "desktop_extension_isolation must not be disabled by backup restore")
        assertFalse(Isolation.fallbackAllowed(), "desktop_sandbox_fallback_in_app must not be enabled by backup restore")
        assertTrue(PluginSandbox.enabledSetting(), "desktop_extension_sandbox must not be disabled by backup restore")
        assertEquals("", ExternalPlayers.chosenMpv(), "external_mpv_path_key must not be overwritten by backup restore")

        val prefs = defaultPrefs()
        for (key in securityKeys) {
            assertFalse(prefs.contains(key), "Security preference $key must remain unset after restore")
        }
        assertNull(prefs.getString("desktop_extension_sandbox_trusted", null))
        assertNull(prefs.getString("external_mpv_path_key", null))
        assertNull(prefs.getString("desktop_torrent_sha256", null))
        assertNull(prefs.getStringSet("desktop_isolation_in_app_v2", null))

        // Non-security settings remain transferable
        assertTrue(prefs.getBoolean("show_hd_key", false))
        assertEquals("keep-me", prefs.getString("app_theme_key", null))
        assertEquals(8099, prefs.getInt("desktop_torrent_port", 0))
    }

    @Test
    fun restoreBlocksFutureKeysUnderSecurityPrefixes() {
        val backupFile = BackupUtils.BackupFile(
            datastore = BackupUtils.BackupVars(null, null, null, null, null, null),
            settings = BackupUtils.BackupVars(
                bool = mapOf(
                    "desktop_extension_isolation_mode" to false,
                    "desktop_sandbox_future_policy" to true,
                ),
                int = null,
                string = mapOf(
                    "desktop_extension_sandbox_allowlist" to "untrusted-ext",
                ),
                float = null,
                long = null,
                stringSet = mapOf(
                    "desktop_isolation_in_app_v3" to setOf("untrusted-ext"),
                ),
            ),
        )

        val ctx = AndroidRuntime.context
        BackupUtils.restore(ctx, backupFile, restoreSettings = true, restoreDataStore = false)
        SharedPreferencesImpl.flushAll()

        val prefs = defaultPrefs()
        for (key in futureSecurityKeys) {
            assertFalse(prefs.contains(key), "Future security preference $key must not be restored")
        }
    }

    @Test
    fun exportExcludesDesktopSecurityPreferencesAndPrefixes() {
        defaultPrefs().edit()
            .putBoolean("desktop_extension_isolation", false)
            .putBoolean("desktop_sandbox_fallback_in_app", true)
            .putBoolean("desktop_extension_sandbox", false)
            .putString("desktop_extension_sandbox_trusted", "trusted-ext")
            .putString("external_mpv_path_key", "/custom/mpv")
            .putString("desktop_torrent_sha256", "deadbeef")
            .putStringSet("desktop_isolation_in_app_v2", setOf("moved-ext"))
            .putBoolean("desktop_sandbox_future_policy", true)
            .putBoolean("show_hd_key", true)
            .putString("app_theme_key", "exported-value")
            .putInt("desktop_torrent_port", 8098)
            .apply()
        SharedPreferencesImpl.flushAll()

        val backup = BackupUtils.getBackup(AndroidRuntime.context)
        val exportedSettingsKeys = buildSet {
            backup.settings.bool?.keys?.let(::addAll)
            backup.settings.int?.keys?.let(::addAll)
            backup.settings.string?.keys?.let(::addAll)
            backup.settings.float?.keys?.let(::addAll)
            backup.settings.long?.keys?.let(::addAll)
            backup.settings.stringSet?.keys?.let(::addAll)
        }

        for (key in securityKeys + listOf("desktop_sandbox_future_policy")) {
            assertFalse(key in exportedSettingsKeys, "Security preference $key must not be exported in backup")
        }

        assertEquals(true, backup.settings.bool?.get("show_hd_key"))
        assertEquals("exported-value", backup.settings.string?.get("app_theme_key"))
        assertEquals(8098, backup.settings.int?.get("desktop_torrent_port"))
    }

    @Test
    fun secretsNeverTravelInBackups() {
        for (key in listOf(
            "sign_in_clients/MAL_SECRET",
            "sign_in_clients/SIMKL_SECRET",
            "oauth_payload/anilist",
            "mal_oauth_code_verifier",
            "auth_tokens/0",
            "desktop_stremio_addons_v1",
            "desktop_iptv_playlists",
            "desktop_torrent_enabled",
            "desktop_kids_profiles",
            "some_extension_api_key",
            "anilist_token",
        )) {
            assertFalse(BackupUtils.isTransferable(key, "value"), "$key must not travel in a backup")
        }
        assertFalse(BackupUtils.isTransferable("playlist", "https://example.org/get.php?username=u&password=p"))
        assertFalse(BackupUtils.isTransferable("addon", "https://example.org/config?api_key=abc/manifest.json"))
        assertFalse(BackupUtils.isTransferable("login", "{\"token\":\"abc\"}"))
        assertFalse(BackupUtils.isTransferable("server", "https://user:pass@example.org/"))
        // allowlist: an unknown key stays behind, whoever wrote it
        assertFalse(BackupUtils.isTransferable("author_filter", "someone"))
        assertFalse(BackupUtils.isTransferable("some_extension_setting", "value"))
        assertFalse(BackupUtils.isTransferable("PREBUILT_REPOSITORIES", "[]"))
        assertFalse(BackupUtils.isTransferable("download_header_cache", "{\"Cookie\":\"session=abc\"}"))
        assertFalse(BackupUtils.isTransferable("auto_update_plugins", true))
        assertFalse(BackupUtils.isTransferable("auto_download_plugins_key2", 3))
        assertTrue(BackupUtils.isTransferable("0/user_pinned_providers", "Example"))
        assertTrue(BackupUtils.isTransferable("result_watch_state_data", "{}"))
        assertTrue(BackupUtils.isTransferable("app_theme_key", "dark"))
        assertTrue(BackupUtils.isTransferable("user_pinned_providers", "Example"))
        assertTrue(BackupUtils.isTransferable("desktop_torrent_port", 8099))
        assertTrue(BackupUtils.isTransferable("REPOSITORIES_KEY", "[{\"url\":\"https://example.org/repo.json\"}]"))
    }

    @Test
    fun restoreIgnoresSecretsTorrentAndHttpRepositories() {
        val backupFile = BackupUtils.BackupFile(
            datastore = BackupUtils.BackupVars(
                bool = null, int = null,
                string = mapOf(
                    "sign_in_clients/MAL_SECRET" to "must-not-land",
                    "REPOSITORIES_KEY" to "[{\"iconUrl\":null,\"name\":\"Good\",\"url\":\"https://example.org/repo.json\"},{\"iconUrl\":null,\"name\":\"Bad\",\"url\":\"http://example.org/repo.json\"}]",
                ),
                float = null, long = null, stringSet = null,
            ),
            settings = BackupUtils.BackupVars(
                bool = mapOf("desktop_torrent_enabled" to true, "show_hd_key" to true),
                int = null,
                string = mapOf("desktop_stremio_addons_v1" to "must-not-land"),
                float = null, long = null, stringSet = null,
            ),
        )
        val ctx = AndroidRuntime.context
        try {
            BackupUtils.restore(ctx, backupFile, restoreSettings = true, restoreDataStore = true)
            SharedPreferencesImpl.flushAll()
            val data = ctx.getSharedPreferences(PREFERENCES_NAME, android.content.Context.MODE_PRIVATE)
            assertFalse(data.contains("sign_in_clients/MAL_SECRET"))
            val repos = data.getString("REPOSITORIES_KEY", "") ?: ""
            assertTrue("https://example.org/repo.json" in repos, "https repository is kept: $repos")
            assertFalse("http://example.org" in repos, "http repository is dropped: $repos")
            assertFalse(defaultPrefs().contains("desktop_torrent_enabled"), "a backup must not turn torrents on")
            assertFalse(defaultPrefs().contains("desktop_stremio_addons_v1"))
        } finally {
            ctx.getSharedPreferences(PREFERENCES_NAME, android.content.Context.MODE_PRIVATE)
                .edit().remove("REPOSITORIES_KEY").remove("sign_in_clients/MAL_SECRET").apply()
            defaultPrefs().edit().remove("desktop_torrent_enabled").remove("desktop_stremio_addons_v1").apply()
            SharedPreferencesImpl.flushAll()
        }
    }

    @Test
    fun restoreSummarySaysWhatWillHappen() {
        val backupFile = BackupUtils.BackupFile(
            datastore = BackupUtils.BackupVars(
                int = null,
                string = mapOf(
                    "REPOSITORIES_KEY" to "[{\"iconUrl\":null,\"name\":\"Example Repo\",\"url\":\"https://example.org/repo.json\"}]",
                    "DESKTOP_BACKUP_PLUGINS" to "[{\"internalName\":\"ExampleProvider\",\"url\":\"https://example.org/Example.cs3\"}]",
                    "sign_in_clients/SIMKL_SECRET" to "ignored",
                ),
                bool = mapOf("desktop_torrent_enabled" to true),
                float = null, long = null, stringSet = null,
            ),
            settings = BackupUtils.BackupVars(
                bool = null,
                int = null, string = null, float = null, long = null, stringSet = null,
            ),
        )
        val summary = BackupUtils.restoreSummary(backupFile)
        assertTrue("Repositories: 1" in summary, summary)
        assertTrue("https://example.org/repo.json" in summary, summary)
        assertTrue("Extensions to download again: 1" in summary, summary)
        assertTrue("ExampleProvider" in summary, summary)
        assertTrue("asks to turn torrents ON. That is ignored" in summary, summary)
        assertTrue("no file hash are not downloaded again" in summary, summary)
        assertTrue("Nothing has been changed yet" in summary, summary)
    }

    @Test
    fun oversizedBackupFileIsRefused() {
        assertEquals("hello", BackupUtils.readBackupText("hello".byteInputStream()))
        val big = object : java.io.InputStream() {
            private var left = BackupUtils.MAX_BACKUP_BYTES + 1
            override fun read(): Int = if (left-- > 0) 'a'.code else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (left <= 0) return -1
                val n = minOf(len, left)
                b.fill('a'.code.toByte(), off, off + n)
                left -= n
                return n
            }
        }
        assertNull(BackupUtils.readBackupText(big))
    }

    @Test
    fun secretsAreNeitherExportedNorRestored() {
        val ctx = AndroidRuntime.context
        val store = ctx.getSharedPreferences("rebuild_preference", 0)
        val secretKeys = listOf(
            "auth_tokens/anilist/0",
            "sign_in_clients/SIMKL_SECRET",
            "sign_in_clients/TMDB_KEY",
            "oauth_payload/simkl",
            "mal_oauth_code_verifier",
        )
        val defaultSecretKeys = listOf("desktop_stremio_addons_v1", "desktop_iptv_playlists")
        try {
            val storeEdit = store.edit()
            for (key in secretKeys) storeEdit.putString(key, "current-secret-value")
            storeEdit.putString("user_pinned_providers", "exported-value").apply()
            val defaultEdit = defaultPrefs().edit()
            for (key in defaultSecretKeys) defaultEdit.putString(key, "current-secret-value")
            defaultEdit.apply()
            SharedPreferencesImpl.flushAll()

            val backup = BackupUtils.getBackup(ctx)
            val exportedKeys = buildSet {
                for (vars in listOf(backup.datastore, backup.settings)) {
                    vars.bool?.keys?.let(::addAll)
                    vars.int?.keys?.let(::addAll)
                    vars.string?.keys?.let(::addAll)
                    vars.float?.keys?.let(::addAll)
                    vars.long?.keys?.let(::addAll)
                    vars.stringSet?.keys?.let(::addAll)
                }
            }
            for (key in secretKeys + defaultSecretKeys) {
                assertFalse(key in exportedKeys, "Secret $key must not be exported in backup")
            }
            assertEquals("exported-value", backup.datastore.string?.get("user_pinned_providers"))

            // a backup that still carries secrets in plaintext (made by an older version, or by hand) must not
            // overwrite the ones stored here
            val hostile = BackupUtils.BackupFile(
                datastore = BackupUtils.BackupVars(
                    bool = null, int = null, float = null, long = null, stringSet = null,
                    string = secretKeys.associateWith { "backup-plaintext-secret" } +
                        ("user_pinned_providers" to "restored-value"),
                ),
                settings = BackupUtils.BackupVars(
                    bool = null, int = null, float = null, long = null, stringSet = null,
                    string = defaultSecretKeys.associateWith { "backup-plaintext-secret" },
                ),
            )
            BackupUtils.restore(ctx, hostile, restoreSettings = true, restoreDataStore = true)
            SharedPreferencesImpl.flushAll()
            for (key in secretKeys) {
                assertEquals("current-secret-value", store.getString(key, null), "Restore must not overwrite $key")
            }
            for (key in defaultSecretKeys) {
                assertEquals("current-secret-value", defaultPrefs().getString(key, null), "Restore must not overwrite $key")
            }
            assertEquals("restored-value", store.getString("user_pinned_providers", null))
        } finally {
            val storeEdit = store.edit()
            for (key in secretKeys + "user_pinned_providers") storeEdit.remove(key)
            storeEdit.apply()
            val defaultEdit = defaultPrefs().edit()
            for (key in defaultSecretKeys) defaultEdit.remove(key)
            defaultEdit.apply()
            SharedPreferencesImpl.flushAll()
        }
    }
}
