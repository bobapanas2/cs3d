package com.lagradost.desktop.isolate

import android.util.Log
import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.utils.PREFERENCES_NAME
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.SharedPreferencesImpl
import dalvik.system.BaseDexClassLoader
import java.io.File

/**
 * Tracks preference keys written by extension code (loaded via [BaseDexClassLoader]) in the main app process,
 * such as API tokens or login keys an extension that runs in the app saved for itself.
 *
 * Registered keys are allowlisted for sandbox settings sync ([IsolatedHost.settingsSnapshot]) while strict
 * app-reserved prefixes and names remain unconditionally blocked so app secrets never enter the sandbox.
 * Each key also remembers which extension wrote it, when that is known: a key of an extension that runs in the
 * app (trusted) is then kept out of the sandbox entirely, and in the worker only its owner may read it back.
 * Keys registered before owners were recorded have no owner and keep their old treatment.
 */
object ExtensionKeyRegistry {
    private const val TAG = "ExtensionKeyRegistry"
    internal const val DEFAULT_STORE = "${AndroidRuntime.PACKAGE_NAME}_preferences"
    internal const val DATA_STORE = PREFERENCES_NAME
    private val TRACKED_STORES = setOf(DEFAULT_STORE, DATA_STORE)

    /**
     * Strict app-reserved key prefixes and names that extension code may never register or sync into the sandbox.
     * Covers app desktop preferences, profile-scoped keys, sync account tokens/IDs, OAuth payloads and client secrets,
     * DataStoreHelper keys (including profile PINs), backups, downloads, subtitles, seen providers, and sync provider keys.
     */
    private val appReservedKey = Regex(
        "^(" +
            "desktop_|" +
            "\\d+/|" +
            "auth_tokens(?:/|$)|" +
            "auth_ids(?:/|$)|" +
            "auth_|" +
            "oauth_payload(?:/|$)|" +
            "sign_in_clients(?:/|$)|" +
            "mal_oauth_|" +
            "data_store_helper|" +
            "BACKUP_|" +
            "download|" +
            "subs_|" +
            "seen_providers|" +
            "result_|" +
            "mal_|" +
            "anilist_|" +
            "simkl_|" +
            "kitsu_|" +
            "oauth" +
            ")",
        RegexOption.IGNORE_CASE,
    )

    private val walker: StackWalker = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE)
    private val lock = Any()
    private val keys = HashMap<String, MutableSet<String>>()
    /** store -> key -> the file of the extension that wrote it (absent: written before owners were recorded, or by a settings session) */
    private val owners = HashMap<String, MutableMap<String, String>>()
    private var loadedFile: File? = null

    /** Monotonic counter bumped only when a preference write could affect the sandbox settings snapshot (skips watch-position & desktop_* writes). */
    @JvmField
    val syncRelevantEpoch = java.util.concurrent.atomic.AtomicLong(0L)

    /** True if [key] matches an app-reserved prefix or name and must never be registered or synced as extension-owned. */
    fun isAppReserved(key: String): Boolean = key.isBlank() || appReservedKey.containsMatchIn(key)

    /** Installs the SharedPreferences commit hook in the main app process (no-op in the sandbox worker process). */
    fun install() {
        if (System.getProperty("cloudstream.worker") != null) {
            SharedPreferencesImpl.onCommitted = null
            return
        }
        SharedPreferencesImpl.onCommitted = ::onPreferencesCommitted
    }

    /** True if [key] in [store] is registered as extension-owned and passes the app-reserved guard. */
    fun isAllowed(store: String, key: String): Boolean {
        if (store !in TRACKED_STORES || isAppReserved(key)) return false
        return synchronized(lock) {
            ensureLoadedLocked()
            keys[store]?.contains(key) == true
        }
    }

    /** Snapshot of registered keys for [store] (for diagnostics and tests). */
    internal fun registeredKeys(store: String): Set<String> = synchronized(lock) {
        ensureLoadedLocked()
        keys[store]?.toSet().orEmpty()
    }

    /** Which extension file wrote each registered key of [store], for the keys whose writer is known. */
    internal fun keyOwners(store: String): Map<String, String> = synchronized(lock) {
        ensureLoadedLocked()
        owners[store]?.toMap().orEmpty()
    }

    /** Clears all registered keys in memory and deletes the persisted registry file (e.g. on Erase all data). */
    fun clear() {
        com.lagradost.desktop.sandbox.SandboxGate.run(java.util.function.Supplier {
            synchronized(lock) {
                keys.clear()
                owners.clear()
                val file = registryFile()
                loadedFile = file
                runCatching { file?.delete() }
            }
        })
    }

    /** Forces a reload from disk on the next access (used by tests verifying persistence). */
    internal fun reload() {
        synchronized(lock) {
            keys.clear()
            owners.clear()
            loadedFile = null
            ensureLoadedLocked()
        }
    }

    /** The file of the extension whose code is on the stack (the first dex class loader), or null when no extension is writing */
    private fun writerExtension(): String? = walker.walk { frames ->
        frames.map { it.declaringClass.classLoader }.filter { it is BaseDexClassLoader }.findFirst().orElse(null)
    }?.let { com.lagradost.cloudstream3.plugins.PluginManager.pluginFileOfLoader(it) }

    private fun isExtensionOnStack(): Boolean = walker.walk { frames ->
        frames.anyMatch { it.declaringClass.classLoader is BaseDexClassLoader }
    }

    private fun isUiThread(): Boolean =
        java.awt.EventQueue.isDispatchThread() || android.os.Looper.myLooper() == android.os.Looper.getMainLooper()

    private fun isActiveSettingsSessionUiCommit(): Boolean =
        Isolation.isSettingsSessionActive() && isUiThread()

    internal fun onPreferencesCommitted(store: String, putKeys: Set<String>, removedKeys: Set<String>, cleared: Boolean) {
        if (store !in TRACKED_STORES) {
            // Extension-owned preference file (synced under "files" in settingsSnapshot)
            if (cleared || putKeys.isNotEmpty() || removedKeys.isNotEmpty()) syncRelevantEpoch.incrementAndGet()
            return
        }
        // Fast path: normal app writes to app-reserved prefixes (0/..., desktop_*, result_*, auth_tokens/..., etc.)
        // skip both the sandbox sync epoch bump and the stack walk so playback and UI writes incur minimal overhead.
        val candidatePuts = putKeys.filter { !isAppReserved(it) }
        val candidateRemovals = removedKeys.filter { !isAppReserved(it) }
        if (!cleared && candidatePuts.isEmpty() && candidateRemovals.isEmpty()) return

        // Any non-reserved write in default/data store (e.g. DNS, NSFW, extension settings) may change settingsSnapshot.
        syncRelevantEpoch.incrementAndGet()

        val inSettingsSession = isActiveSettingsSessionUiCommit()
        val writer = writerExtension()
        // an extension whose file is unknown still registers its keys; only the owner record needs the file
        if (!inSettingsSession && writer == null && !isExtensionOnStack()) return

        var registryChanged = false
        var shouldSync = false
        synchronized(lock) {
            ensureLoadedLocked()
            val set = keys.getOrPut(store) { LinkedHashSet() }
            val storeOwners = owners.getOrPut(store) { HashMap() }
            if (cleared) {
                if (set.isNotEmpty()) {
                    set.clear()
                    registryChanged = true
                }
                if (storeOwners.isNotEmpty()) {
                    storeOwners.clear()
                    registryChanged = true
                }
                shouldSync = true
            }
            for (k in candidateRemovals) {
                if (set.remove(k)) registryChanged = true
                if (storeOwners.remove(k) != null) registryChanged = true
                shouldSync = true
            }
            for (k in candidatePuts) {
                if (set.add(k)) registryChanged = true
                // remember whose key this is, so it is synced only for that extension and read back only by it
                if (writer != null && storeOwners.put(k, writer) != writer) registryChanged = true
                shouldSync = true
            }
            if (set.isEmpty()) keys.remove(store)
            if (storeOwners.isEmpty()) owners.remove(store)
            if (registryChanged) saveLocked()
        }
        if (shouldSync && !Isolation.isSettingsSessionActive()) {
            com.lagradost.desktop.sandbox.SandboxGate.run(java.util.function.Supplier {
                IsolatedHost.notifySettingsChanged()
            })
        }
    }

    internal fun registryFile(): File? =
        if (AndroidRuntime.isInitialized) File(AndroidRuntime.dataDir, "isolation/extension_keys.json") else null

    private fun ensureLoadedLocked() {
        com.lagradost.desktop.sandbox.SandboxGate.run(java.util.function.Supplier {
            val file = registryFile() ?: return@Supplier
            if (loadedFile == file) return@Supplier
            keys.clear()
            owners.clear()
            loadedFile = file
            if (!file.isFile) return@Supplier
            runCatching {
                val tree = mapper.readTree(file)
                if (tree != null && tree.isObject) {
                    tree.properties().forEach { (store, node) ->
                        if (store !in TRACKED_STORES) return@forEach
                        val set = LinkedHashSet<String>()
                        val storeOwners = HashMap<String, String>()
                        when {
                            // the current shape: key -> the extension file that wrote it (null when unknown)
                            node.isObject -> node.properties().forEach { (k, owner) ->
                                if (!isAppReserved(k)) {
                                    set.add(k)
                                    owner?.takeIf { !it.isNull }?.asText()?.takeIf { it.isNotBlank() }?.let { storeOwners[k] = it }
                                }
                            }
                            // the earlier shape: a plain list of keys, owners unknown
                            node.isArray -> node.forEach { el ->
                                val k = el.asText()
                                if (!isAppReserved(k)) set.add(k)
                            }
                        }
                        if (set.isNotEmpty()) keys[store] = set
                        if (storeOwners.isNotEmpty()) owners[store] = storeOwners
                    }
                }
            }.onFailure { Log.w(TAG, "could not read extension key registry: ${it.message}") }
        })
    }

    private fun saveLocked() {
        com.lagradost.desktop.sandbox.SandboxGate.run(java.util.function.Supplier {
            val file = registryFile() ?: return@Supplier
            loadedFile = file
            runCatching {
                file.parentFile?.mkdirs()
                val root = mapper.createObjectNode()
                for ((store, set) in keys) {
                    if (set.isEmpty()) continue
                    val node = mapper.createObjectNode()
                    set.sorted().forEach { k ->
                        val owner = owners[store]?.get(k)
                        if (owner != null) node.put(k, owner) else node.putNull(k)
                    }
                    root.set<JsonNode>(store, node)
                }
                val tmp = File(file.path + ".tmp")
                tmp.writeText(mapper.writeValueAsString(root), Charsets.UTF_8)
                try {
                    java.nio.file.Files.move(
                        tmp.toPath(),
                        file.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    )
                } catch (_: Exception) {
                    file.outputStream().use { out -> tmp.inputStream().use { it.copyTo(out) } }
                    tmp.delete()
                }
            }.onFailure { Log.w(TAG, "could not save extension key registry: ${it.message}") }
        })
    }
}
