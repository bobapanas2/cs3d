package com.lagradost.desktop

import com.lagradost.cloudstream3.BuildConfig

/**
 * What the app says about itself and where its people are. New versions come from the GitHub releases of [REPO]; the updater
 * (update/UpdateCheck.kt) downloads and installs them from there.
 *
 * Boba Cloudstream Windows is a public fork of CS3D ([UPSTREAM_REPO_URL]), which is built on CloudStream. The fork keeps the
 * upstream credits, the GPL-3.0 license and the TMDB disclaimer; it is not an official release of CS3D or CloudStream. The
 * updater must only ever point at the fork ([REPO]), never at upstream, or the app would update itself into plain CS3D.
 */
object AppInfo {
    const val REPO = "bobapanas2/cs3d"
    const val REPO_URL = "https://github.com/$REPO"
    const val RELEASES_URL = "$REPO_URL/releases"

    /** CS3D upstream, kept for credit in About; never used by the updater */
    const val UPSTREAM_REPO_URL = "https://github.com/lelouchcodes11/cs3d"

    /** The product name with its system: "Boba Cloudstream Windows", or "Linux"/"macOS" on the other builds */
    val productName: String = when {
        DesktopPlatform.isWindows -> "Boba Cloudstream Windows"
        DesktopPlatform.isMac -> "Boba Cloudstream macOS"
        else -> "Boba Cloudstream Linux"
    }

    /** Short name for tight places (rail, tray menu) */
    const val SHORT_NAME = "Boba Cloudstream"

    /** Credit line shown next to the Boba name (About, diagnostics, crash log): the upstream work stays credited */
    const val CREDIT_LINE = "Fork publik berbasis CS3D dan CloudStream \u2014 bukan rilis resmi CS3D atau CloudStream."

    val version: String = BuildConfig.DESKTOP_VERSION

    /** 0.x versions and suffixed builds (e.g. 1.5.0-beta.1) are pre-releases */
    val isPreRelease: Boolean get() = version.startsWith("0.") || version.contains('-')
}
