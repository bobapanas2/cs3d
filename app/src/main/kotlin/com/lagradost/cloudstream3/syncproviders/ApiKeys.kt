package com.lagradost.cloudstream3.syncproviders

import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.removeKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey

/**
 * The API clients and keys of AniList, MyAnimeList, Simkl, TMDB, OpenSubtitles and AnimeSkip.
 *
 * This build carries no key or client secret of its own, and none from upstream either: a key baked into a shared
 * binary is public, spends somebody else's quota and can be revoked at any time. Every user registers their own free
 * client or key once and enters it in Settings > Accounts & security > Sign-in keys; a service whose key is missing
 * stays off and says so instead of sending requests with an empty or borrowed key. The values are stored encrypted
 * at rest (see SharedPreferencesImpl).
 */
object ApiKeys {
    private const val FOLDER = "sign_in_clients"

    enum class Key(val label: String, val secret: Boolean = false) {
        ANILIST_ID("AniList client ID"),
        MAL_ID("MyAnimeList client ID"),
        MAL_SECRET("MyAnimeList client secret (only for App Type web)", secret = true),
        SIMKL_ID("Simkl client ID"),
        SIMKL_SECRET("Simkl client secret", secret = true),
        TMDB_KEY("TMDB API key", secret = true),
        OPENSUBTITLES_KEY("OpenSubtitles API key", secret = true),
        ANIMESKIP_CLIENT_ID("AnimeSkip client ID"),
    }

    /** What the user entered, if anything */
    fun saved(key: Key): String? = getKey<String>(FOLDER, key.name)?.trim()?.takeIf { it.isNotEmpty() && it != "null" }

    /** Kept for the settings dialog: there is never a built-in value to fall back on */
    fun hasBuiltIn(key: Key): Boolean = false

    /** The value in use: the user's, else empty (the service then stays off) */
    fun get(key: Key): String = saved(key) ?: ""

    fun set(key: Key, value: String?) {
        val clean = value?.trim().orEmpty()
        if (clean.isEmpty()) removeKey(FOLDER, key.name) else setKey(FOLDER, key.name, clean)
    }

    val aniList: String get() = get(Key.ANILIST_ID)
    val mal: String get() = get(Key.MAL_ID)
    val malSecret: String get() = get(Key.MAL_SECRET)
    val simklId: String get() = get(Key.SIMKL_ID)
    val simklSecret: String get() = get(Key.SIMKL_SECRET)
    val tmdb: String get() = get(Key.TMDB_KEY)
    val openSubtitles: String get() = get(Key.OPENSUBTITLES_KEY)
    val animeSkipClientId: String get() = get(Key.ANIMESKIP_CLIENT_ID)

    /** The keys a service needs before it can sign in (Simkl's secret is only needed by the browser flow, not by the PIN) */
    fun missingFor(idPrefix: String, browserFlow: Boolean = false): List<Key> = when (idPrefix) {
        "anilist" -> listOf(Key.ANILIST_ID)
        "mal" -> listOf(Key.MAL_ID)
        "simkl" -> if (browserFlow) listOf(Key.SIMKL_ID, Key.SIMKL_SECRET) else listOf(Key.SIMKL_ID)
        "opensubtitles" -> listOf(Key.OPENSUBTITLES_KEY)
        "anime-skip" -> listOf(Key.ANIMESKIP_CLIENT_ID)
        else -> emptyList()
    }.filter { get(it).isEmpty() }
}
