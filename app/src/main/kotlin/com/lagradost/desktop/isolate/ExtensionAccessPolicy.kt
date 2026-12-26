package com.lagradost.desktop.isolate

/**
 * Who may ask the app for what, on behalf of an extension in the sandbox.
 *
 * The sandbox worker is one shared process, so these rules are enforced where the app can still say no: in the app itself, before it opens its
 * browser or hands cookies back (see [IsolatedHost.serve]), and in the snapshot of preferences it sends into the worker. An extension may use
 * the app's browser only for its own sites: the hosts its providers and extractors declared when it loaded ([registeredHostsOf] in
 * [IsolatedHost]), their subdomains and the same registrable domain (a provider on `www.example.com` also answers on `api.example.com`).
 * Anything else is refused, so one extension cannot harvest the login cookies or the Cloudflare clearance of a site that belongs to another
 * extension (or to the user) by asking the app to fetch it.
 */
internal object ExtensionAccessPolicy {
    /** The field the worker stamps with the file of the extension that is asking (see ExtensionWorker.askApp); the app checks it against the loaded extensions */
    const val CALLER_FIELD = "callerPath"

    fun hostOf(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val uri = runCatching { java.net.URI(url.trim()) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        return uri.host?.lowercase()?.trim('.')?.takeIf { it.isNotBlank() }
    }

    // second-level suffixes under which registrable domains sit one label deeper (example.co.id, not co.id)
    private val secondLevelSuffixes = setOf(
        "ac.id", "co.id", "or.id", "sch.id", "web.id", "my.id", "biz.id",
        "co.uk", "org.uk", "ac.uk", "com.au", "net.au", "org.au", "co.nz", "org.nz",
        "com.br", "com.ar", "com.mx", "com.co", "com.pe", "com.ve", "com.ec",
        "co.jp", "co.kr", "com.cn", "com.tw", "com.hk", "com.sg", "com.my",
        "com.ph", "com.vn", "co.th", "co.in", "com.pk", "com.bd", "com.np",
        "co.za", "com.ng", "com.eg", "com.tr", "com.pl", "com.ua", "com.ru",
        "com.es", "com.pt", "co.il", "com.sa", "com.ae", "com.qa", "com.kw",
    )

    // shared hosting suffixes: two tenants of one of these are different sites, so a sibling subdomain is not the same site
    private val sharedSuffixes = setOf(
        "github.io", "gitlab.io", "netlify.app", "vercel.app", "herokuapp.com",
        "blogspot.com", "wordpress.com", "sites.google.com", "firebaseapp.com",
        "web.app", "pages.dev", "workers.dev", "r2.dev", "glitch.me", "repl.co",
        "pythonanywhere.com", "azurewebsites.net", "cloudfront.net", "s3.amazonaws.com",
    )

    private fun isIp(host: String): Boolean =
        host.contains(':') || host.all { it.isDigit() || it == '.' }

    /** The registrable domain of [host], approximated without a public-suffix list (last two labels, three under a known second-level suffix) */
    fun registrableDomain(host: String): String {
        val h = host.lowercase().trim('.')
        if (isIp(h)) return h
        val labels = h.split('.').filter { it.isNotEmpty() }
        if (labels.size <= 2) return h
        val lastTwo = labels.takeLast(2).joinToString(".")
        return if (lastTwo in secondLevelSuffixes) labels.takeLast(3).joinToString(".") else lastTwo
    }

    /**
     * Whether [host] belongs to the site(s) an extension declared: the declared host itself, a subdomain of it, its parent domain, or another
     * subdomain of the same registrable domain. Sibling tenants of a shared hosting suffix never count as the same site.
     */
    fun hostAllowed(host: String?, registeredHosts: Collection<String>): Boolean {
        val h = host?.lowercase()?.trim('.')?.takeIf { it.isNotBlank() } ?: return false
        for (raw in registeredHosts) {
            val r = raw.lowercase().trim('.')
            if (r.isBlank()) continue
            if (h == r || h.endsWith(".$r") || r.endsWith(".$h")) return true
            if (isIp(h) || isIp(r)) continue
            val domain = registrableDomain(h)
            if (domain == registrableDomain(r) && domain !in sharedSuffixes) return true
        }
        return false
    }

    /** Cookies that only prove a Cloudflare check was passed; they carry no login and are what the browser help exists to hand back */
    fun isClearanceCookie(name: String): Boolean =
        name == "cf_clearance" || name == "__cf_bm" || name == "__cflb" || name.startsWith("cf_chl_")

    /**
     * Whether a cookie the app's browser holds may be handed to an extension: a clearance cookie of a page the app opened for it, or any
     * cookie of the extension's own site. A login cookie of another site never goes back.
     */
    fun cookieMayReturn(cookieName: String, cookieDomain: String, registeredHosts: Collection<String>): Boolean {
        if (isClearanceCookie(cookieName)) return true
        return hostAllowed(cookieDomain.trimStart('.'), registeredHosts)
    }

    /** A preference key that looks like it holds a credential */
    private val sensitiveKey = Regex(
        "token|secret|password|passwd|credential|cookie|session|auth|api[_-]?key|private[_-]?key|\\bpin\\b",
        RegexOption.IGNORE_CASE,
    )

    fun isSensitiveKey(key: String): Boolean = sensitiveKey.containsMatchIn(key)

    /** Letters and digits only, lower case: "Anime Pahe!" and "animepahe" are the same name for ownership matching */
    fun normalizeName(name: String): String = name.lowercase().filter { it.isLetterOrDigit() }

    /**
     * Whether a preference file plausibly belongs to an extension with one of [ownerNames] (its internal name and provider names): the file
     * is named after the extension, or starts/ends with its name. Short names match only exactly, so "CS" does not claim every file.
     */
    fun fileOwnedBy(fileName: String, ownerNames: Collection<String>): Boolean {
        val file = normalizeName(fileName)
        if (file.isEmpty()) return false
        for (raw in ownerNames) {
            val owner = normalizeName(raw)
            if (owner.isEmpty()) continue
            if (file == owner) return true
            if (owner.length >= 4 && (file.startsWith(owner) || file.endsWith(owner) || owner.startsWith(file))) return true
        }
        return false
    }
}
