package com.lagradost.cloudstream3.plugins

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** Repository links as people paste them, and plugin lists with an entry the app cannot read */
class RepositoryParsingTest {
    private val raw = "https://raw.githubusercontent.com/user/repo/builds/repo.json"

    @Test
    fun plainAddressesStayAsTheyAre() {
        assertEquals(raw, RepositoryManager.repoLinkToUrl(raw))
        assertEquals(raw, RepositoryManager.repoLinkToUrl("  $raw  "))
        // http is refused: code must not be fetched over a connection anyone on the path can rewrite
        assertNull(RepositoryManager.repoLinkToUrl("http://example.org/repo.json"))
        // ...except on this same PC, where a developer serves a repository locally
        assertEquals("http://localhost:8080/repo.json", RepositoryManager.repoLinkToUrl("http://localhost:8080/repo.json"))
        assertEquals("http://127.0.0.1:8080/repo.json", RepositoryManager.repoLinkToUrl("http://127.0.0.1:8080/repo.json"))
    }

    @Test
    fun deepLinksGiveTheRepositoryAddress() {
        assertEquals(raw, RepositoryManager.repoLinkToUrl("cloudstreamrepo://raw.githubusercontent.com/user/repo/builds/repo.json"))
        assertEquals(raw, RepositoryManager.repoLinkToUrl("cloudstreamrepo://$raw"))
        assertEquals(raw, RepositoryManager.repoLinkToUrl("https://cs.repo/?raw.githubusercontent.com/user/repo/builds/repo.json"))
        assertEquals(raw, RepositoryManager.repoLinkToUrl("https://cs.repo/?$raw"))
    }

    @Test
    fun shortCodesAreNotLinks() {
        assertNull(RepositoryManager.repoLinkToUrl("megarepo"))
        assertNull(RepositoryManager.repoLinkToUrl("!abc"))
    }

    @Test
    fun shortCodesAreRefusedNotResolved() = kotlinx.coroutines.runBlocking {
        // no third-party shortener decides which repository gets added
        assertNull(RepositoryManager.parseRepoUrl("megarepo"))
        assertNull(RepositoryManager.parseRepoUrl("!abc"))
        assertNull(RepositoryManager.parseRepoUrl("http://example.org/repo.json"))
        assertEquals(raw, RepositoryManager.parseRepoUrl(raw))
    }

    @Test
    fun deepLinksToHttpAreRefused() {
        assertNull(RepositoryManager.repoLinkToUrl("cloudstreamrepo://http://example.org/repo.json"))
        assertNull(RepositoryManager.repoLinkToUrl("https://cs.repo/?http://example.org/repo.json"))
        assertNull(RepositoryManager.repoLinkToUrl("https://user:pass@example.org/repo.json"))
    }

    @Test
    fun shortenerAddressesAreRefused() {
        // the short address itself as a repository address: the stored address would stay the short link,
        // so its owner would decide which code the automatic updater fetches
        assertNull(RepositoryManager.repoLinkToUrl("https://cutt.ly/abc123"))
        assertNull(RepositoryManager.repoLinkToUrl("https://py.md/abc"))
        assertNull(RepositoryManager.repoLinkToUrl("cloudstreamrepo://cutt.ly/abc123"))
        assertNull(RepositoryManager.repoLinkToUrl("https://cs.repo/?cutt.ly/abc123"))
        assertEquals(false, RepositoryManager.isSecureRepositoryUrl("https://bit.ly/abc"))
        assertEquals(false, RepositoryManager.isSecureRepositoryUrl("https://www.cutt.ly/abc"))
        assertEquals(false, RepositoryManager.isSecureRepositoryUrl("https://cutt.ly./abc"))
    }

    @Test
    fun secureUrlRule() {
        assertEquals(true, RepositoryManager.isSecureRepositoryUrl("https://example.org/repo.json"))
        assertEquals(false, RepositoryManager.isSecureRepositoryUrl("http://example.org/repo.json"))
        assertEquals(true, RepositoryManager.isSecureRepositoryUrl("http://[::1]:8080/repo.json"))
        assertEquals(false, RepositoryManager.isSecureRepositoryUrl("ftp://example.org/repo.json"))
        assertEquals(false, RepositoryManager.isSecureRepositoryUrl("not a url"))
    }

    private fun entry(name: String, authors: String = "[\"someone\"]") = """
        {"url":"https://example.org/$name.cs3","status":1,"version":3,"apiVersion":1,"name":"$name","internalName":"$name",
         "authors":$authors,"description":null,"repositoryUrl":"https://example.org","tvTypes":["Movie"],"language":"en",
         "iconUrl":null,"fileSize":1234,"fileHash":null,"extraField":true}
    """.trimIndent()

    @Test
    fun oneBrokenEntryKeepsTheOthers() {
        val list = RepositoryManager.parsePluginList("[${entry("One")}, ${entry("Broken", "null")}, null, ${entry("Two")}]")
        assertEquals(listOf("One", "Two"), list.map { it.internalName })
        assertEquals(3, list[0].version)
        assertEquals(listOf("someone"), list[1].authors)
    }

    @Test
    fun notAListIsAnError() {
        assertFailsWith<Exception> { RepositoryManager.parsePluginList("<html>rate limited</html>") }
        assertFailsWith<Exception> { RepositoryManager.parsePluginList("{\"name\":\"repo\"}") }
    }
}
