package com.lagradost.desktop.isolate

import android.util.Log
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ArrayNode
import com.lagradost.cloudstream3.APIHolder
import kotlin.reflect.full.createInstance
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.UnsafeSSL
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.insecureApp
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.network.initClient
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.plugins.PluginData
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.syncproviders.SyncIdName
import com.lagradost.cloudstream3.utils.AppContextUtils.updateHasTrailers
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.UiHost
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import java.io.File
import kotlin.system.exitProcess

/**
 * The program that runs in the AppContainer (see [AppContainerLauncher] and [IsolatedHost]): the engine of the app without a window, with the extensions
 * loaded into it. It answers the app's requests (load an extension, search, load a title, get the links of an episode) and asks the app for the few
 * things that need a screen or the user's rights: a hidden browser for a Cloudflare check, a message for the user, an address to open.
 * Everything it can reach on this PC is what the container was granted: its own data folder, the extension files (read only), the program files.
 */
object ExtensionWorker {
    private const val TAG = "ExtensionWorker"

    @Volatile
    private var peer: RpcPeer? = null

    private val browser = WorkerBrowser({ peer }, { callingExtension() })

    /**
     * A request of this process to the app, answered on the calling thread (null: there is no app to ask, or it did not answer).
     * The body is stamped with the extension that is asking — whose code is on the stack, or the one a call is being served for — and any
     * stamp the caller put there itself is overwritten: the app lends its browser only for that extension's own sites, and an extension must
     * not be able to ask in another extension's name through this door.
     */
    internal fun askApp(op: String, body: JsonNode, timeoutMs: Long): JsonNode? {
        if (body is com.fasterxml.jackson.databind.node.ObjectNode) {
            val caller = callingExtension()
            if (caller != null) body.put(ExtensionAccessPolicy.CALLER_FIELD, caller) else body.remove(ExtensionAccessPolicy.CALLER_FIELD)
        }
        return runCatching { runBlocking { peer?.call(op, body, timeoutMs) } }.getOrNull()
    }

    /**
     * What an extension's load(context) is given: the activity, as in the app (CNCVerse's plugins cast it to AppCompatActivity; the application object fails that cast and
     * the extension does not load at all)
     */
    @Volatile internal var pluginContext: android.content.Context? = null
    @Volatile internal var appliedDns: Int = -1
    private val clientInitLock = Any()

    internal fun ensureHttpClientsInitialized(ctx: android.content.Context = pluginContext ?: AndroidRuntime.context) {
        DesktopBootstrap.awaitCryptoProvider()
        if (appliedDns != -1) return
        synchronized(clientInitLock) {
            if (appliedDns != -1) return
            val defaultPrefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(ctx)
            val dns = runCatching { defaultPrefs.getInt(ctx.getString(R.string.dns_key), 0) }.getOrDefault(0)
            app.initClient(ctx, ignoreSSL = false)
            @OptIn(UnsafeSSL::class)
            insecureApp.initClient(ctx, ignoreSSL = true)
            appliedDns = dns
            Log.i(TAG, "initialized HTTP clients in the sandbox (DNS=$dns)")
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        // the protocol owns standard output; whatever an extension prints goes to standard error (the app logs it)
        val protocolOut = System.out
        System.setOut(System.err)
        System.setProperty("java.awt.headless", "true")
        val dataDir = File(System.getProperty("cloudstream.data") ?: error("no data folder"))
        installPreferenceGuard()
        val activity = DesktopBootstrap.initWorker(dataDir)
        pluginContext = activity
        AndroidRuntime.host = WorkerUiHost
        DesktopBootstrap.onCreateWorker(activity)
        appliedDns = -1
        val rpc = RpcPeer("worker", System.`in`, protocolOut) { handle(it) }
        peer = rpc
        rpc.onClosed = { reason -> System.err.println("worker: $reason"); exitProcess(0) }
        WebViewResolver.remote = RemoteBrowser { rpc }
        // an extension that builds a browser view of its own gets a page in the app's browser (see WorkerBrowser); it can also show it to the user in a window of the app
        android.webkit.RemoteBrowsers.factory = browser
        // when the app cannot make a page, the extension is taken out of the sandbox, as before: the app is told which extension it is and moves it into the app
        android.webkit.WebBrowserGate.unavailable = {
            val path = callingExtension()
            if (path != null) runCatching { runBlocking { rpc.call("needsApp", mapper.createObjectNode().put("path", path).put("reason", "a browser of its own"), 60_000) } }
            throw UnsupportedOperationException("a browser is not available in the extension sandbox")
        }
        rpc.start()
        if (System.getProperty("cloudstream.workercds.train") == "true") {
            // Load hot worker runtime classes before exiting so WorkerCds archives them in worker-*.jsa.
            for (cls in arrayOf(
                "com.lagradost.desktop.isolate.IsolationSerde",
                "okhttp3.OkHttpClient\$Builder",
                "com.lagradost.nicehttp.Requests",
                "com.lagradost.cloudstream3.plugins.PluginManager",
                "com.lagradost.desktop.dex.DexCache",
                "com.lagradost.desktop.dex.DexConverter",
                "org.jsoup.Jsoup",
            )) {
                runCatching { Class.forName(cls) }
            }
        } else {
            DesktopBootstrap.warmWorkerAsync(activity)
        }
        System.err.println("worker: ready (pid ${ProcessHandle.current().pid()})")
        Thread.currentThread().join()
    }

    /** What the app can be asked for by an extension: toasts and links to open go to the app, which decides */
    private object WorkerUiHost : UiHost by UiHost.Headless {
        override fun showToast(message: CharSequence, long: Boolean) {
            val p = peer ?: return
            runCatching { runBlocking { p.call("toast", mapper.createObjectNode().put("text", message.toString()).put("long", long), 3_000) } }
        }

        override fun openUrl(url: String): Boolean {
            val p = peer ?: return false
            return runCatching { runBlocking { p.call("openUrl", mapper.createObjectNode().put("url", url), 3_000).asBoolean() } }.getOrDefault(false)
        }

        // a dialog with a page in it (a Cloudflare check): the page is the app's, and so is the window it is shown in
        override fun showDialog(dialog: android.app.Dialog) = browser.dialogShown(dialog)
        override fun dismissDialog(dialog: android.app.Dialog) = browser.dialogDismissed(dialog)
    }

    /** The extension a probe of the tests acts as (set only by the probe operation, which exists only when the tests ask for it) */
    @Volatile internal var probeExtension: String? = null

    /** The extension a call of the app is being served for, carried across the suspensions of that call (null outside one) */
    private val servingExtension = ThreadLocal<String?>()

    private class ServingExtension(private val path: String?) : kotlinx.coroutines.ThreadContextElement<String?> {
        companion object Key : kotlin.coroutines.CoroutineContext.Key<ServingExtension>
        override val key: kotlin.coroutines.CoroutineContext.Key<ServingExtension> get() = Key
        override fun updateThreadContext(context: kotlin.coroutines.CoroutineContext): String? {
            val old = servingExtension.get()
            servingExtension.set(path)
            return old
        }
        override fun restoreThreadContext(context: kotlin.coroutines.CoroutineContext, oldState: String?) {
            servingExtension.set(oldState)
        }
    }

    /**
     * The file of the extension that is asking: whose code is on the call stack (the first class of a dex class loader), else the extension
     * a call is being served for (an HTTP interceptor runs on a thread where the extension that made the request is suspended, not stacked).
     */
    internal fun callingExtension(): String? =
        StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).walk { frames ->
            frames.map { it.declaringClass.classLoader }.filter { it is dalvik.system.BaseDexClassLoader }.findFirst().orElse(null)
        }?.let { PluginManager.pluginFileOfLoader(it) } ?: servingExtension.get() ?: probeExtension

    private val providerCache = java.util.concurrent.ConcurrentHashMap<Pair<String, String>, MainAPI>()

    private fun provider(path: String, name: String): MainAPI {
        val key = path to name
        providerCache[key]?.let { return it }
        val found = APIHolder.allProviders.toList().firstOrNull { it.name == name && it.sourcePlugin == path }
            ?: error("no provider $name in $path")
        providerCache[key] = found
        return found
    }

    private val cloneLock = Any()

    /**
     * A call for a cloned site (Settings > General > Clone site: an extension's provider under another address). The copy is made here, from the
     * extension's own class, the first time it is called for (and again after the extension was loaded anew): the app only knows what it is a copy of.
     */
    private fun ensureClone(b: JsonNode) {
        val parentName = b.get("cloneOf")?.asText() ?: return
        val path = b.get("path")?.asText() ?: return
        val name = b.get("api")?.asText() ?: return
        synchronized(cloneLock) {
            val all = APIHolder.allProviders.toList()
            if (all.any { it.name == name && it.sourcePlugin == path }) return
            val parent = all.firstOrNull { it.name == parentName && it.sourcePlugin == path } ?: return
            val copy = parent::class.createInstance().apply {
                this.name = name
                b.get("cloneLang")?.asText()?.takeIf { it.isNotBlank() }?.let { lang = it }
                mainUrl = b.get("cloneUrl").asText().trimEnd('/')
                canBeOverridden = false
                sourcePlugin = path
            }
            APIHolder.allProviders.add(copy)
            providerCache[path to name] = copy
            System.err.println("worker: cloned site $name (${copy.mainUrl}) of $parentName")
        }
    }

    internal suspend fun handle(req: RpcPeer.Incoming): JsonNode? =
        kotlinx.coroutines.withContext(ServingExtension(req.body.get("path")?.asText()?.takeIf { it.isNotBlank() })) { handleNow(req) }

    private suspend fun handleNow(req: RpcPeer.Incoming): JsonNode? {
        val b = req.body
        if (b.has("cloneOf")) ensureClone(b)
        return when (req.op) {
            "ping" -> mapper.createObjectNode().put("pid", ProcessHandle.current().pid())
            // how much of its memory the program uses (the app shows it in the log when something is slow)
            "stats" -> Runtime.getRuntime().let { r ->
                mapper.createObjectNode()
                    .put("usedMb", (r.totalMemory() - r.freeMemory()) / 1_048_576)
                    .put("committedMb", r.totalMemory() / 1_048_576)
                    .put("maxMb", r.maxMemory() / 1_048_576)
                    .put("threads", Thread.activeCount())
                    .put("openInterceptors", WorkerInterceptors.openCount())
                    .put("activeVerifiers", WorkerVerifiers.activeCount())
            }
            // what the tests ask: what this process can do on the PC (only when the app that started it asked for the probe)
            "probe" -> if (System.getProperty("cloudstream.workerprobe") != null) {
                if (b.hasNonNull("trace")) ensureHttpClientsInitialized()
                SandboxProbe.run(b)
            } else error("unknown operation probe")
            "settings" -> {
                applySettings(b)
                providerMainPagesSnapshot()
            }
            "clearCooldowns" -> {
                com.lagradost.desktop.runtime.web.CloudflareGate.clearRetryCooldowns()
                null
            }
            "loadPlugin" -> loadPlugin(b)
            "unloadPlugin" -> {
                val path = b.get("path").asText()
                WorkerVerifiers.stopForPlugin(path)
                WorkerInterceptors.clearForPlugin(path)
                providerCache.keys.removeIf { it.first == path }
                PluginManager.unloadPlugin(path)
                null
            }
            // an update that is about to replace a loaded extension: its code is converted now, so the swap (unload, load) finds it ready
            "prepare" -> { com.lagradost.desktop.dex.DexCache.jarFor(File(b.get("path").asText())); null }
            "mainPage" -> {
                val api = provider(b.get("path").asText(), b.get("api").asText())
                val page = api.getMainPage(b.get("page").asInt(1), MainPageRequest(b.get("name").asText(), b.get("data").asText(), b.get("horizontal").asBoolean()))
                page?.let { response ->
                    val lists = mapper.createArrayNode()
                    for (list in response.items) {
                        lists.add(mapper.createObjectNode().put("name", list.name).put("horizontal", list.isHorizontalImages).also { n ->
                            n.set<JsonNode>("list", mapper.createArrayNode().also { a -> list.list.forEach { a.add(IsolationSerde.write(it, com.lagradost.cloudstream3.SearchResponse::class.java)) } })
                        })
                    }
                    mapper.createObjectNode().put("hasNext", response.hasNext).also { it.set<JsonNode>("lists", lists) }
                }
            }
            "search" -> {
                val api = provider(b.get("path").asText(), b.get("api").asText())
                val result = api.search(b.get("q").asText(), b.get("page").asInt(1))
                result?.let { r -> mapper.createObjectNode().put("hasNext", r.hasNext).also { n -> n.set<JsonNode>("items", searchItems(r.items)) } }
            }
            "quickSearch" -> {
                val api = provider(b.get("path").asText(), b.get("api").asText())
                api.quickSearch(b.get("q").asText())?.let { mapper.createObjectNode().also { n -> n.set<JsonNode>("items", searchItems(it)) } }
            }
            "load" -> {
                val api = provider(b.get("path").asText(), b.get("api").asText())
                api.load(b.get("url").asText())?.let { IsolationSerde.write(it, com.lagradost.cloudstream3.LoadResponse::class.java) }
            }
            "getLoadUrl" -> {
                val api = provider(b.get("path").asText(), b.get("api").asText())
                val syncNameText = b.get("syncName").asText()
                val syncName = SyncIdName.values().firstOrNull { it.name == syncNameText } ?: return null
                api.getLoadUrl(syncName, b.get("id").asText())?.let { mapper.valueToTree<JsonNode>(it) }
            }
            "verifierStart" -> {
                val path = b.get("path").asText()
                val api = provider(path, b.get("api").asText())
                val data = b.get("data")?.takeIf { !it.isNull }?.asText()
                val requestedId = b.get("id")?.takeIf { !it.isNull }?.asText()
                WorkerVerifiers.start(path, api, data, requestedId)
            }
            "verifierStop" -> {
                WorkerVerifiers.stop(b.get("id").asText())
                null
            }
            "loadLinks" -> {
                val api = provider(b.get("path").asText(), b.get("api").asText())
                val ok = api.loadLinks(
                    b.get("data").asText(), b.get("casting").asBoolean(),
                    { sub: SubtitleFile -> req.emit("sub", mapper.valueToTree<JsonNode>(sub)) },
                    { link: ExtractorLink -> req.emit("link", IsolationSerde.write(link, ExtractorLink::class.java)) },
                )
                mapper.createObjectNode().put("ok", ok)
            }
            // an extractor the extension registered, asked for by the app (a trailer, an extension in the app that meets that host)
            "extract" -> {
                val api = extractor(b)
                api.getUrl(
                    b.get("url").asText(), b.get("referer")?.takeIf { !it.isNull }?.asText(),
                    { sub: SubtitleFile -> req.emit("sub", mapper.valueToTree<JsonNode>(sub)) },
                    { link: ExtractorLink -> req.emit("link", IsolationSerde.write(link, ExtractorLink::class.java)) },
                )
                null
            }
            "extractorUrl" -> {
                val api = extractor(b)
                mapper.valueToTree<JsonNode>(api.getExtractorUrl(b.get("id").asText()))
            }
            "hasInterceptor" -> {
                val api = provider(b.get("path").asText(), b.get("api").asText())
                val link = IsolationSerde.read(b.get("link"), ExtractorLink::class.java) ?: error("not a link")
                mapper.valueToTree<JsonNode>(WorkerInterceptors.interceptorOf(api, link) != null)
            }
            "interceptOpen" -> WorkerInterceptors.open(provider(b.get("path").asText(), b.get("api").asText()), b)
            "interceptRead" -> WorkerInterceptors.read(b)
            "interceptClose" -> { WorkerInterceptors.close(b.get("id").asLong()); null }
            // what the app's page of an extension's browser did (see RemoteBrowserHost), and the user's Cancel in the window that shows it
            "wvEvent" -> browser.event(b)
            "dialogCancel" -> { browser.cancel(b.get("id").asText()); null }
            else -> error("unknown operation ${req.op}")
        }
    }

    private fun searchItems(items: List<com.lagradost.cloudstream3.SearchResponse>): ArrayNode =
        mapper.createArrayNode().also { a -> items.forEach { a.add(IsolationSerde.write(it, com.lagradost.cloudstream3.SearchResponse::class.java)) } }

    /** Preference file -> the extension it belongs to, as the app told this process (see IsolatedHost.settingsSnapshot) */
    private val preferenceFileOwners = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** Shared store -> key -> the extension that key belongs to (the app's word, plus keys an extension claimed by writing them here) */
    private val preferenceKeyOwners = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.ConcurrentHashMap<String, String>>()

    @Volatile private var sharedStores: Set<String>? = null

    private fun sharedStoreNames(): Set<String> = sharedStores ?: setOf(
        androidx.preference.PreferenceManager.getDefaultSharedPreferencesName(AndroidRuntime.context),
        "rebuild_preference",
    ).also { sharedStores = it }

    /**
     * Who may read or write a preference in this shared process: the app's own code always, an extension only its own — its preference file,
     * and in the shared stores the keys that are its (named by the app, or claimed by writing them here first). Another extension's file or
     * key answers as if it were absent. This is a fence inside one process, not a wall: code that goes around this API (reading the files of
     * this process directly) is stopped by nothing here, which is why the app also filters what it sends in the first place.
     */
    internal fun preferenceGuard(store: String, key: String?, write: Boolean): Boolean {
        // the common case first, without walking the stack to find the caller: a read nobody owns
        if (store in sharedStoreNames()) {
            if (key == null) return !write || callingExtension() == null // reading all is filtered key by key; clearing a shared store would wipe every extension
            val owners = preferenceKeyOwners.getOrPut(store) { java.util.concurrent.ConcurrentHashMap() }
            val owner = owners[key]
            if (owner == null && !write) return true
            val caller = callingExtension() ?: return true
            if (owner != null) return owner == caller
            // only a credential-looking key is claimed by writing it: an ordinary shared key stays shared,
            // and no extension can claim an app setting (the DNS choice and the like) away from the others
            if (ExtensionAccessPolicy.isSensitiveKey(key)) owners.putIfAbsent(key, caller)
            return true
        }
        val owner = preferenceFileOwners[store]
        if (owner == null && !write) return true
        val caller = callingExtension() ?: return true
        if (owner != null) return owner == caller
        preferenceFileOwners.putIfAbsent(store, caller)
        return true
    }

    internal fun installPreferenceGuard() {
        com.lagradost.desktop.runtime.SharedPreferencesImpl.accessGuard = ::preferenceGuard
    }

    /**
     * What the app tells this process (see IsolatedHost.settingsSnapshot): its settings that extensions read, the data store keys that are a
     * sandboxed extension's, those extensions' own preference files, whose each of them is, and the browser's user agent. Merged into this
     * process's preferences: what an extension saved here itself (a token it refreshed) is not taken away, but a file the app no longer sends
     * (its extension left the sandbox, or runs in the app now) is dropped from here.
     */
    internal fun applySettings(payload: JsonNode) {
        val ctx = AndroidRuntime.context
        payload.get("userAgent")?.asText()?.takeIf { it.isNotBlank() }?.let { Log.i(TAG, "the app's user agent: $it"); WebViewResolver.webViewUserAgent = it; com.lagradost.desktop.runtime.web.WebRuntime.reportedUserAgent = it }
        val defaultPrefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(ctx)
        merge(defaultPrefs, payload.get("default"))
        merge(ctx.getSharedPreferences("rebuild_preference", 0), payload.get("store"))
        payload.get("files")?.fields()?.forEach { (name, values) ->
            if (!com.lagradost.desktop.runtime.SharedPreferencesImpl.isHostPreferenceName(name) && Regex("[A-Za-z0-9._-]{1,120}").matches(name)) {
                merge(ctx.getSharedPreferences(name, 0), values)
            }
        }
        payload.get("dropFiles")?.forEach { node ->
            val name = node.asText()
            if (Regex("[A-Za-z0-9._-]{1,120}").matches(name) && !com.lagradost.desktop.runtime.SharedPreferencesImpl.isHostPreferenceName(name)) {
                runCatching { ctx.getSharedPreferences(name, 0).edit().clear().apply() }
                preferenceFileOwners.remove(name)
            }
        }
        // files the app says belong to an extension that runs in the app: any copy an earlier version left in here is dropped
        payload.get("excludedFiles")?.forEach { node ->
            val name = node.asText()
            if (Regex("[A-Za-z0-9._-]{1,120}").matches(name) && !com.lagradost.desktop.runtime.SharedPreferencesImpl.isHostPreferenceName(name)) {
                runCatching { ctx.getSharedPreferences(name, 0).edit().clear().apply() }
                preferenceFileOwners.remove(name)
            }
        }
        if (payload.get("full")?.asBoolean() == true) {
            // app-account keys never belong in here; drop any an earlier version let into this process's stores
            runCatching {
                for (prefs in listOf(defaultPrefs, ctx.getSharedPreferences("rebuild_preference", 0))) {
                    val edit = prefs.edit()
                    var changed = false
                    for (key in prefs.all.keys) {
                        if (ExtensionKeyRegistry.isAppReserved(key)) { edit.remove(key); changed = true }
                    }
                    if (changed) edit.apply()
                }
            }
        }
        payload.get("owners")?.let { owners ->
            owners.get("files")?.fields()?.forEach { (name, owner) ->
                owner.asText()?.takeIf { it.isNotBlank() }?.let { preferenceFileOwners[name] = it }
            }
            val defaultStore = androidx.preference.PreferenceManager.getDefaultSharedPreferencesName(ctx)
            for ((field, store) in listOf("default" to defaultStore, "store" to "rebuild_preference")) {
                owners.get(field)?.fields()?.forEach { (key, owner) ->
                    owner.asText()?.takeIf { it.isNotBlank() }?.let {
                        preferenceKeyOwners.getOrPut(store) { java.util.concurrent.ConcurrentHashMap() }[key] = it
                    }
                }
            }
        }
        // settings that take effect only when the HTTP client or provider config is updated (the worker starts before receiving the app's settings
        // so HTTP clients are initialized once on initial sync, and rebuilt only when DNS changes at runtime)
        runCatching {
            val dns = defaultPrefs.getInt(ctx.getString(R.string.dns_key), 0)
            DesktopBootstrap.awaitCryptoProvider()
            synchronized(clientInitLock) {
                if (dns != appliedDns) {
                    app.initClient(ctx, ignoreSSL = false)
                    @OptIn(UnsafeSSL::class)
                    insecureApp.initClient(ctx, ignoreSSL = true)
                    appliedDns = dns
                    Log.i(TAG, "applied DNS setting $dns in the sandbox")
                }
            }
            MainAPI.settingsForProvider.enableAdult = defaultPrefs.getBoolean(ctx.getString(R.string.enable_nsfw_on_providers_key), false)
        }
        runCatching { ctx.updateHasTrailers() }
    }

    internal fun providerMainPagesSnapshot(): JsonNode {
        val providers = mapper.createArrayNode()
        for (p in APIHolder.allProviders.toList()) {
            if (p is RemoteMainAPI) continue
            val path = p.sourcePlugin ?: continue
            val mainPage = runCatching {
                p.mainPage.map { ProviderDescriptor.MainPageDescriptor(it.name, it.data, it.horizontalImages) }
            }.onFailure {
                Log.w(TAG, "could not refresh mainPage for ${p.name}: ${it.message}")
            }.getOrNull() ?: continue
            val entry = mapper.createObjectNode()
                .put("path", path)
                .put("name", p.name)
            entry.set<JsonNode>("mainPage", mapper.valueToTree(mainPage))
            providers.add(entry)
        }
        return mapper.createObjectNode().also { it.set<JsonNode>("providers", providers) }
    }

    private fun merge(prefs: android.content.SharedPreferences, settings: JsonNode?) {
        if (settings == null || !settings.isObject) return
        val edit = prefs.edit()
        settings.fields().forEach { (key, spec) ->
            val v = spec.get("v")
            when (spec.get("t")?.asText()) {
                "s" -> edit.putString(key, v.asText())
                "i" -> edit.putInt(key, v.asInt())
                "l" -> edit.putLong(key, v.asLong())
                "f" -> edit.putFloat(key, v.floatValue())
                "b" -> edit.putBoolean(key, v.asBoolean())
                "set" -> edit.putStringSet(key, v.map { it.asText() }.toSet())
                "rm" -> edit.remove(key) // removed in the app since the last copy
            }
        }
        edit.apply()
    }

    private suspend fun loadPlugin(b: JsonNode): JsonNode {
        ensureHttpClientsInitialized()
        val path = b.get("path").asText()
        val version = b.get("version")?.asInt(-1) ?: -1
        val data = PluginData(b.get("internalName").asText(), b.get("url")?.asText(), true, path, version)
        val loaded = PluginManager.loadPluginFile(pluginContext ?: AndroidRuntime.context, File(path), data)
        val result = mapper.createObjectNode().put("loaded", loaded)
        if (!loaded) return result
        val plugin = PluginManager.plugins[path]
        val providers = APIHolder.allProviders.toList().filter { it.sourcePlugin == path }
        providerCache.keys.removeIf { it.first == path }
        for (p in providers) providerCache[path to p.name] = p
        // the extension's settings page is code that needs the app's window and is not run for a sandboxed extension (see Isolation.openSettings); it only says that it has one, so the app can explain that on the click;
        // a video interceptor is run here, for the app's player (see WorkerInterceptors); a browser view gets a page in the app (see WorkerBrowser). The video actions an extension
        // registers (open in another player) have nothing to run in on the desktop (the app lists none), so they stay here, unused.
        val hasSettings = (plugin as? Plugin)?.openSettings != null
        val array = mapper.createArrayNode()
        for (p in providers) {
            array.add(ProviderDescriptor.from(p, overridesInterceptor(p), overridesVerifier(p)).toJson())
        }
        result.set<JsonNode>("providers", array)
        result.set<JsonNode>(
            "extractors",
            mapper.createArrayNode().also { a ->
                com.lagradost.cloudstream3.utils.extractorApis.toList().filter { it.sourcePlugin == path }
                    .forEach {
                        a.add(
                            mapper.createObjectNode()
                                .put("name", it.name)
                                .put("mainUrl", it.mainUrl)
                                .put("requiresReferer", it.requiresReferer)
                                .put("hasCustomExtractorUrl", overridesExtractorUrl(it)),
                        )
                    }
            },
        )
        result.put("hasSettings", hasSettings)
        return result
    }

    private fun extractor(b: JsonNode): ExtractorApi {
        val path = b.get("path")?.asText()
        val name = b.get("name")?.asText().orEmpty()
        val mainUrl = b.get("mainUrl")?.takeIf { !it.isNull }?.asText()?.takeIf { it.isNotEmpty() }
        val all = com.lagradost.cloudstream3.utils.extractorApis.toList()
        val found = if (mainUrl != null) {
            all.firstOrNull { it.sourcePlugin == path && it.name == name && it.mainUrl == mainUrl }
        } else {
            all.firstOrNull { it.sourcePlugin == path && it.name == name }
        }
        return found ?: error("no extractor $name" + (if (mainUrl != null) " ($mainUrl)" else ""))
    }

    internal fun overridesExtractorUrl(api: ExtractorApi): Boolean =
        runCatching { api.javaClass.getMethod("getExtractorUrl", String::class.java).declaringClass != ExtractorApi::class.java }.getOrDefault(false)

    internal fun overridesInterceptor(api: MainAPI): Boolean =
        runCatching { api.javaClass.getMethod("getVideoInterceptor", ExtractorLink::class.java).declaringClass != MainAPI::class.java }.getOrDefault(false)

    internal fun overridesVerifier(api: MainAPI): Boolean =
        runCatching {
            api.javaClass.getMethod("extractorVerifierJob", String::class.java, kotlin.coroutines.Continuation::class.java).declaringClass != MainAPI::class.java
        }.getOrDefault(false)

    private val resolveSeq = java.util.concurrent.atomic.AtomicLong(0L)

    /** The hidden browser of an extension (a Cloudflare check, a page that shows the video address only to a browser) is the app's: the app opens it and sends what it sees */
    internal class RemoteBrowser(private val rpc: () -> RpcPeer) : WebViewResolver.Remote {
        companion object {
            internal const val MAX_REQUEST_BODY_BYTES = 1_048_576
        }

        override suspend fun resolve(
            resolver: WebViewResolver, request: Request, requestCallBack: (Request) -> Boolean,
        ): Pair<Request?, List<Request>> {
            val resolveId = "wv-${resolveSeq.incrementAndGet()}"
            val body = mapper.createObjectNode()
                .put("resolveId", resolveId)
                .put("url", request.url.toString())
                .put("method", request.method)
                .put("useOkhttp", resolver.useOkhttp)
                .put("intercept", source(resolver.interceptUrl))
                .put("userAgent", resolver.userAgent)
                .put("script", resolver.script)
                .put("timeout", resolver.timeout)
            body.set<JsonNode>("headers", mapper.valueToTree(request.headers.toMultimap().mapValues { it.value.firstOrNull().orEmpty() }))
            body.set<JsonNode>("additional", mapper.valueToTree(resolver.additionalUrls.map { source(it) }))
            request.body?.takeIf { !it.isOneShot() }?.let { reqBody ->
                val declared = runCatching { reqBody.contentLength() }.getOrDefault(-1L)
                if (declared <= MAX_REQUEST_BODY_BYTES) {
                    val buf = okio.Buffer()
                    if (runCatching { reqBody.writeTo(buf) }.isSuccess && buf.size <= MAX_REQUEST_BODY_BYTES) {
                        val bytes = buf.readByteArray()
                        body.put("body", java.util.Base64.getEncoder().encodeToString(bytes))
                        val contentType = reqBody.contentType()?.toString() ?: request.header("Content-Type")
                        if (!contentType.isNullOrBlank()) body.put("contentType", contentType)
                    } else {
                        Log.w(TAG, "initial webview request body exceeded $MAX_REQUEST_BODY_BYTES bytes and was omitted")
                    }
                } else {
                    Log.w(TAG, "initial webview request body ($declared bytes) exceeded $MAX_REQUEST_BODY_BYTES bytes and was omitted")
                }
            }
            val collected = ArrayList<Request>()
            var final: Request? = null
            // a Cloudflare check may be held until its extension is the one in use (see IsolatedHost.webview): the call waits as long
            val cloudflareSolve = source(resolver.interceptUrl) == ".^"
            val hold = if (cloudflareSolve) 190_000 else 15_000
            // the extension says "enough" by returning true from its callback (it saw the .m3u8 it waits for): ask the host to stop the page cooperatively
            // so the host still emits final cookies and webViewUserAgent before closing the page instead of losing them to abrupt cancellation
            val stop = java.util.concurrent.atomic.AtomicBoolean(false)
            // stamped with the extension that is asking, as askApp does: the app opens its browser only for that extension's own sites
            callingExtension()?.let { body.put(ExtensionAccessPolicy.CALLER_FIELD, it) }
            val reply: JsonNode? = kotlinx.coroutines.coroutineScope {
                val peerRef = rpc()
                val stopBody = mapper.createObjectNode().put("resolveId", resolveId)
                val d = async {
                    peerRef.call("webview", body, resolver.timeout + hold) { op, node ->
                        when (op) {
                            "request" -> runCatching { toRequest(node) }
                                .onFailure { Log.w(TAG, "failed to reconstruct webview request: ${it.message ?: it.javaClass.simpleName}", it) }
                                .getOrNull()?.let { r ->
                                    synchronized(collected) { collected += r }
                                    if (requestCallBack(r) && !cloudflareSolve && stop.compareAndSet(false, true)) {
                                        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                                            runCatching { peerRef.call("webviewStop", stopBody, 5_000) }
                                        }
                                    }
                                }
                            "script" -> resolver.scriptCallback?.invoke(node.asText())
                        }
                    }
                }
                d.await()
            }
            if (reply == null) return null to synchronized(collected) { collected.toList() }
            // the cookies the app's browser holds for this site (and allowed redirect hosts) are reconciled into this process's jar
            val reconciledHosts = reply.get("hosts")?.mapNotNull { it.asText()?.takeIf { h -> h.isNotBlank() } }.orEmpty()
            val incomingCookies = reply.get("cookies")?.mapNotNull { c ->
                runCatching {
                    val parsed = mapper.treeToValue(c, com.lagradost.desktop.runtime.web.WebCookie::class.java)
                    parsed.copy(sameSite = com.lagradost.desktop.runtime.web.WebCookies.normalizeSameSite(parsed.sameSite))
                }.getOrNull()
            }.orEmpty()
            if (reconciledHosts.isNotEmpty() || incomingCookies.isNotEmpty()) {
                com.lagradost.desktop.runtime.web.WebCookies.reconcileHosts(reconciledHosts, incomingCookies)
            }
            // Cloudflare ties its clearance to the user agent that passed the check: this process's requests use the browser's from now on
            reply.get("userAgent")?.asText()?.takeIf { it.isNotBlank() }?.let { WebViewResolver.webViewUserAgent = it }
            // the extension looks for the clearance in the cookies while its page works (CloudflareKiller does, at every request of the page); here the cookies come only when the page
            // has ended, so it looks once more now that they are in: without that look it never found the clearance the app's browser had earned and went on without it
            if (cloudflareSolve) runCatching { requestCallBack(request) }
            reply.get("final")?.takeIf { !it.isNull }?.let {
                final = runCatching { toRequest(it) }
                    .onFailure { err -> Log.w(TAG, "failed to reconstruct final webview request: ${err.message ?: err.javaClass.simpleName}", err) }
                    .getOrNull()
            }
            val extra = synchronized(collected) { collected.filter { it.url != final?.url } }
            return final to extra
        }

        /** A pattern as text, with the case flag (the browser side builds a Regex from it) */
        private fun source(r: Regex) = if (RegexOption.IGNORE_CASE in r.options) "(?i)" + r.pattern else r.pattern

        internal fun toRequest(node: JsonNode): Request {
            val builder = Request.Builder().url(node.get("url").asText())
            var contentType: String? = node.get("contentType")?.takeIf { !it.isNull }?.asText()?.takeIf { it.isNotBlank() }
            node.get("headers")?.fields()?.forEach { (k, v) ->
                val value = v.asText()
                if (contentType == null && k.equals("Content-Type", ignoreCase = true)) contentType = value
                builder.header(k, value)
            }
            val method = node.get("method")?.asText()?.trim()?.uppercase(java.util.Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: "GET"
            val bodyBytes = node.get("body")?.takeIf { !it.isNull && it.isTextual }?.asText()?.let { encoded ->
                val decoded = java.util.Base64.getDecoder().decode(encoded)
                if (decoded.size <= MAX_REQUEST_BODY_BYTES) decoded else null
            }
            val mediaType = contentType?.let { okhttp3.MediaType.run { it.toMediaTypeOrNull() } }
            val reqBody = when {
                bodyBytes != null && okhttp3.internal.http.HttpMethod.permitsRequestBody(method) ->
                    okhttp3.RequestBody.run { bodyBytes.toRequestBody(mediaType) }
                okhttp3.internal.http.HttpMethod.requiresRequestBody(method) ->
                    okhttp3.RequestBody.run { ByteArray(0).toRequestBody(mediaType) }
                else -> null
            }
            return builder.method(method, reqBody).build()
        }
    }
}
