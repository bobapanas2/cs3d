package com.lagradost.desktop.isolate

import com.lagradost.cloudstream3.mapper
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.runtime.AndroidRuntime
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith

/** The app lends its browser and its cookies only for an extension's own sites, and preferences only to their owner */
class ExtensionAccessPolicyTest {

    @Test
    fun ownSiteAndItsDomainAreAllowed() {
        val hosts = setOf("animepahe.pw", "www.drakorkita.example.co.id")
        for (host in listOf(
            "animepahe.pw", "www.animepahe.pw", "api.animepahe.pw", "i.animepahe.pw",
            "drakorkita.example.co.id", "api.drakorkita.example.co.id", "example.co.id",
        )) assertTrue(ExtensionAccessPolicy.hostAllowed(host, hosts), "$host is the extension's own site")
    }

    @Test
    fun otherSitesAreRefused() {
        val hosts = setOf("animepahe.pw")
        for (host in listOf(
            "example.com", "animepahe.pw.evil.example", "notanimepahe.pw", "animepahe.com",
            "mail.google.com", "127.0.0.1", "", null,
        )) assertFalse(ExtensionAccessPolicy.hostAllowed(host, hosts), "$host is not the extension's site")
        assertFalse(ExtensionAccessPolicy.hostAllowed("animepahe.pw", emptySet()), "no declared site, no browser")
    }

    @Test
    fun sharedHostingSiblingsAreNotTheSameSite() {
        val hosts = setOf("mysite.github.io")
        assertTrue(ExtensionAccessPolicy.hostAllowed("mysite.github.io", hosts))
        assertTrue(ExtensionAccessPolicy.hostAllowed("www.mysite.github.io", hosts))
        assertFalse(ExtensionAccessPolicy.hostAllowed("othersite.github.io", hosts), "another tenant is another site")
        assertTrue(ExtensionAccessPolicy.hostAllowed("github.io", hosts), "the parent of a declared host stays allowed")
    }

    @Test
    fun registrableDomainKnowsSecondLevelSuffixes() {
        assertEquals("example.co.id", ExtensionAccessPolicy.registrableDomain("www.example.co.id"))
        assertEquals("example.com", ExtensionAccessPolicy.registrableDomain("api.example.com"))
        assertEquals("127.0.0.1", ExtensionAccessPolicy.registrableDomain("127.0.0.1"))
    }

    @Test
    fun onlyClearanceAndOwnSiteCookiesReturn() {
        val hosts = setOf("animepahe.pw")
        assertTrue(ExtensionAccessPolicy.cookieMayReturn("cf_clearance", ".mirror.example.net", hosts), "clearance of an opened page")
        assertTrue(ExtensionAccessPolicy.cookieMayReturn("__cf_bm", "animepahe.pw", hosts))
        assertTrue(ExtensionAccessPolicy.cookieMayReturn("session", ".animepahe.pw", hosts), "its own site's cookie")
        assertFalse(ExtensionAccessPolicy.cookieMayReturn("session", ".mirror.example.net", hosts), "login cookie of another site")
        assertFalse(ExtensionAccessPolicy.cookieMayReturn("auth_token", "mail.google.com", hosts))
    }

    @Test
    fun sensitiveKeysAreRecognised() {
        for (key in listOf("api_token", "refreshToken", "password", "site_cookie", "session_id", "api-key", "auth", "pin"))
            assertTrue(ExtensionAccessPolicy.isSensitiveKey(key), key)
        for (key in listOf("sections", "quality", "show_trailers", "dns"))
            assertFalse(ExtensionAccessPolicy.isSensitiveKey(key), key)
    }

    @Test
    fun preferenceFileOwnershipMatchesNames() {
        assertTrue(ExtensionAccessPolicy.fileOwnedBy("Ultima", listOf("Ultima")))
        assertTrue(ExtensionAccessPolicy.fileOwnedBy("ultima_prefs", listOf("Ultima")))
        assertTrue(ExtensionAccessPolicy.fileOwnedBy("AnimePaheSettings", listOf("Anime Pahe")))
        assertFalse(ExtensionAccessPolicy.fileOwnedBy("OtherPlugin", listOf("Ultima")))
        assertFalse(ExtensionAccessPolicy.fileOwnedBy("cs_settings", listOf("CS")), "a short name claims only its exact file")
        assertTrue(ExtensionAccessPolicy.fileOwnedBy("cs", listOf("CS")))
    }

    @Test
    fun preferenceFileOwnerPrefersSandboxedThenInApp() {
        val ownership = IsolatedHost.PreferenceOwnership(
            sandboxed = mapOf("/ext/a.cs3" to listOf("Alpha")),
            inApp = mapOf("/ext/b.cs3" to listOf("Beta")),
        )
        assertEquals("/ext/a.cs3", IsolatedHost.preferenceFileOwner("alpha_prefs", ownership))
        assertEquals(IsolatedHost.IN_APP_FILE, IsolatedHost.preferenceFileOwner("Beta", ownership))
        assertNull(IsolatedHost.preferenceFileOwner("gamma_prefs", ownership))
    }

    @Test
    fun browserAccessNeedsAKnownExtensionAndItsOwnHost() {
        val path = "/ext/policy-test.cs3"
        IsolatedHost.rememberRegisteredHosts(path, listOf("policy.example.com"))
        try {
            // not loaded: a stamp alone does not make an extension known
            val stamped = mapper.createObjectNode()
                .put("url", "https://policy.example.com/home")
                .put(ExtensionAccessPolicy.CALLER_FIELD, path)
            assertFailsWith<IllegalArgumentException> { IsolatedHost.requireBrowserAccess("fetch", stamped) }

            // unattributed and nobody being served: refused
            val anonymous = mapper.createObjectNode().put("url", "https://policy.example.com/home")
            assertFailsWith<IllegalArgumentException> { IsolatedHost.requireBrowserAccess("fetch", anonymous) }

            // a foreign host is refused even for a known extension (served-call attribution needs a loaded extension,
            // so this leg is covered by hostAllowed above; here the refusal must at least not be a success)
            val foreign = mapper.createObjectNode()
                .put("url", "https://bank.example.net/login")
                .put(ExtensionAccessPolicy.CALLER_FIELD, path)
            assertFailsWith<IllegalArgumentException> { IsolatedHost.requireBrowserAccess("webview", foreign) }
        } finally {
            IsolatedHost.rememberRegisteredHosts(path, emptyList())
        }
    }

    @Test
    fun settingsDeltaDropsFilesThatAreNoLongerSent() {
        val old = mapper.createObjectNode()
        old.set<com.fasterxml.jackson.databind.JsonNode>("files", mapper.createObjectNode().also { files ->
            files.set<com.fasterxml.jackson.databind.JsonNode>("gone", mapper.createObjectNode().also {
                it.set<com.fasterxml.jackson.databind.JsonNode>("k", mapper.createObjectNode().put("t", "s").put("v", "secret"))
            })
        })
        val new = mapper.createObjectNode()
        new.set<com.fasterxml.jackson.databind.JsonNode>("files", mapper.createObjectNode())
        val delta = IsolatedHost.settingsDelta(old, new)
        assertEquals(listOf("gone"), delta.get("dropFiles").map { it.asText() })
        assertFalse(delta.get("full").asBoolean())
    }
}

/** In the shared worker process, the preferences API answers an extension only its own file and keys */
class WorkerPreferenceGuardTest {
    @Test
    fun anotherExtensionsPreferencesAnswerAsAbsent() {
        if (!AndroidRuntime.isInitialized || com.lagradost.desktop.runtime.ContextImpl.appResourceTable == null) {
            val dir = if (AndroidRuntime.isInitialized) AndroidRuntime.dataDir
            else File.createTempFile("worker-guard", "").also { it.delete(); it.mkdirs() }
            DesktopBootstrap.init(dir)
        }
        val payload = mapper.createObjectNode()
        payload.set<com.fasterxml.jackson.databind.JsonNode>("owners", mapper.createObjectNode().also { owners ->
            owners.set<com.fasterxml.jackson.databind.JsonNode>("files", mapper.createObjectNode().put("victim_prefs", "/ext/victim.cs3"))
            owners.set<com.fasterxml.jackson.databind.JsonNode>("default", mapper.createObjectNode().put("victim_token", "/ext/victim.cs3"))
        })
        ExtensionWorker.applySettings(payload)
        val defaultStore = androidx.preference.PreferenceManager.getDefaultSharedPreferencesName(AndroidRuntime.context)
        try {
            ExtensionWorker.probeExtension = "/ext/attacker.cs3"
            assertFalse(ExtensionWorker.preferenceGuard("victim_prefs", "api_token", write = false), "another extension's file")
            assertFalse(ExtensionWorker.preferenceGuard("victim_prefs", "api_token", write = true), "writing another extension's file")
            assertFalse(ExtensionWorker.preferenceGuard(defaultStore, "victim_token", write = false), "another extension's key")
            assertFalse(ExtensionWorker.preferenceGuard(defaultStore, null, write = true), "clearing the shared store")
            assertTrue(ExtensionWorker.preferenceGuard("attacker_prefs", "api_token", write = true), "its own new file")
            assertTrue(ExtensionWorker.preferenceGuard(defaultStore, "attacker_token", write = true), "its own new key")

            ExtensionWorker.probeExtension = "/ext/victim.cs3"
            assertTrue(ExtensionWorker.preferenceGuard("victim_prefs", "api_token", write = false), "the owner reads its file")
            assertTrue(ExtensionWorker.preferenceGuard(defaultStore, "victim_token", write = false), "the owner reads its key")
            assertFalse(ExtensionWorker.preferenceGuard("attacker_prefs", "api_token", write = false), "claimed by the writer")
            assertFalse(ExtensionWorker.preferenceGuard(defaultStore, "attacker_token", write = false), "claimed by the writer")

            ExtensionWorker.probeExtension = null
            assertTrue(ExtensionWorker.preferenceGuard("victim_prefs", "api_token", write = false), "the app's own code in the worker")
        } finally {
            ExtensionWorker.probeExtension = null
        }
    }
}
