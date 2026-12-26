package io.github.zapretkvn.android.apps

import java.security.MessageDigest

/**
 * Which apps see the home devices of Tailscale (owner 2026-12-25: «добавь проверку и чтобы чинила программа сама»).
 *
 * Android keeps an app outside the VPN away from the tailnet completely: the names are unknown there, and the VPN app is told nothing about the
 * attempt. An app the person did not choose for the VPN therefore failed without a word (the panel app on the owner's phone). Such an app can
 * be let in «for the home only»: it enters the TUN, the home devices go to the node, all its other traffic goes straight as before.
 *
 * It is not done for every app: inside a VPN an app can see that a VPN is on, and banks and shops refuse to work then.
 */
object HomeApps {
    /** Clients of a server people keep at home. They join by themselves, once: an app the person took out stays out. */
    val KNOWN: Set<String> = setOf(
        "app.alextran.immich",
        "io.homeassistant.companion.android",
        "io.homeassistant.companion.android.minimal",
        "org.openhab.habdroid",
        "org.jellyfin.mobile",
        "dev.jdtech.jellyfin",
        "com.mb.android",
        "tv.emby.embyatv",
        "com.plexapp.android",
        "tv.plex.labs.plexamp",
        "org.xbmc.kore",
        "com.nextcloud.client",
        "com.nextcloud.talk2",
        "it.niedermann.owncloud.notes",
        "com.owncloud.android",
        "eu.opencloud.android",
        "at.bitfire.davdroid",
        "com.synology.dsdrive",
        "com.synology.projectkailash",
        "com.synology.DSaudio",
        "com.synology.dsvideo",
        "com.qnap.qfile",
        "de.astubenbord.paperless_mobile",
        "com.audiobookshelf.app",
        "github.daneren2005.dsub",
        "org.moire.ultrasonic",
        "com.ghenry22.substream2",
        "app.symfonik.music.player",
        "com.github.catfriend1.syncthingandroid",
        "com.github.catfriend1.syncthingfork",
        "com.jgeek00.adguard_home_manager",
        "com.proxmox.app.pve_flutter_frontend",
        "com.github.gotify",
        "com.limelight",
        "com.carriez.flutter_hbb",
        "com.realvnc.viewer.android",
        "com.microsoft.rdc.androidx",
        "org.connectbot",
        "com.server.auditor.ssh.client",
    )

    /**
     * Clients that join the same way, but whose names are not public: the SHA-256 of the package name (owner 2026-12-26: the apps of the
     * server panel are known too). Not the certificate: every build of such an app may be signed with another key.
     */
    private val KNOWN_BY_FINGERPRINT: Set<String> = setOf(
        "e2650ecf34efdb61ceaea1fc7d7072f6329388f2f341a547af3574de609a8006",
        "0760158d09927a7b2a402e0d0e3572c1f47a7a7a97408b1271d487ae33aaa9fe",
    )

    fun isKnown(packageName: String): Boolean = packageName in KNOWN || fingerprint(packageName) in KNOWN_BY_FINGERPRINT

    private fun fingerprint(packageName: String): String =
        MessageDigest.getInstance("SHA-256").digest(packageName.toByteArray()).joinToString("") { "%02x".format(it) }

    /** The VPN choice alone already lets the app see the home. */
    fun seesByVpn(packageName: String, mode: AppScopeMode, allowed: Set<String>): Boolean =
        (packageName in allowed) == (mode == AppScopeMode.Include)

    /** The apps that enter the TUN for the home only. */
    fun homeOnly(mode: AppScopeMode, allowed: Set<String>, blocked: Set<String>, home: Set<String>): Set<String> =
        home.filterNot { it in blocked || seesByVpn(it, mode, allowed) }.toSortedSet()

    /** Known clients that joined now. [offered] remembers every one that joined before, so a removed app is not brought back. */
    fun adoptKnown(installed: Set<String>, mode: AppScopeMode, allowed: Set<String>, blocked: Set<String>, home: Set<String>, offered: Set<String>): Set<String> =
        installed.filter { it !in offered && it !in home && it !in blocked && !seesByVpn(it, mode, allowed) && isKnown(it) }.toSortedSet()

    /**
     * The apps to ask about: installed from a file, as people install the apps of their own servers, outside the VPN, and not asked yet.
     * Russian apps are left out: they are often installed from a file too, never need the home, and dislike a VPN most.
     */
    fun toAsk(state: AppsUiState): List<InstalledApp> = state.apps.filter {
        it.sideloaded && it.enabled && !it.system && !it.packageName.startsWith("ru.") && it.packageName !in state.homeOffered &&
            it.packageName !in state.homePackages && it.packageName !in state.blockedPackages && !seesByVpn(it.packageName, state.scopeMode, state.allowedPackages)
    }

    private val FILE_INSTALLERS = setOf("com.android.shell")

    /** The name of the installing app, as Android remembers it; null: no app, a cable or an old backup. */
    fun isFromFile(installer: String?): Boolean = installer == null || installer in FILE_INSTALLERS || "packageinstaller" in installer
}
