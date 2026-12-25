package io.github.zapretkvn.android.apps

/**
 * Apps that work only together with another installed app, and must stay on the same side of the VPN with it.
 *
 * The owner's phone (2026-12-25): the modified YouTube went through the VPN, the MicroG it signs in with did not, and the feed never came. The
 * person cannot guess that. The same holds for Gemini: its assistant runs inside the Google app. The pairs are data; the rule is one for all.
 *
 * The ticked list means «through the VPN» in one mode and «past the VPN» in the other, so the rule speaks of sides: one app of the pair through
 * the VPN takes the companion there. It is done once for a companion: what the person took out stays out.
 */
object CompanionApps {
    /** [ownUse]: the companion is an app of its own, so clearing the last app of the pair does not clear it. */
    class AppPair(val apps: Set<String>, val companions: Set<String>, val ownUse: Boolean = false)

    val PAIRS: List<AppPair> = listOf(
        AppPair(
            apps = setOf(
                "app.morphe.android.youtube",
                "app.morphe.androoid.youtube",
                "app.morphe.android.apps.youtube.music",
                "app.revanced.android.youtube",
                "app.revanced.android.apps.youtube.music",
                "app.rvx.android.youtube",
                "app.rvx.android.apps.youtube.music",
                "com.vanced.android.youtube",
                "com.vanced.android.apps.youtube.music",
            ),
            // Read from the packages themselves: MicroG RE up to 7.x and ReVanced GmsCore, Morphe MicroG 8.0; the last one is the old Vanced microG.
            companions = setOf("app.revanced.android.gms", "app.morphe.android.gms", "com.mgoogle.android.gms"),
        ),
        AppPair(apps = setOf("com.google.android.apps.bard"), companions = setOf("com.google.android.googlequicksearchbox"), ownUse = true),
    )

    private val byCompanion: Map<String, AppPair> = PAIRS.flatMap { pair -> pair.companions.map { it to pair } }.toMap()
    private val byApp: Map<String, AppPair> = PAIRS.flatMap { pair -> pair.apps.map { it to pair } }.toMap()

    /** Every package the rule looks at. */
    val ALL: Set<String> = byCompanion.keys + byApp.keys

    /** [toVpn]: companions that go through the VPN from now on; the person is told their names. */
    data class Follow(val ticked: Set<String>, val offered: Set<String>, val toVpn: Set<String>)

    /** Whether the companion must be ticked to stand on the side of its apps; null: no app of the pair is installed. */
    private fun mustBeTicked(pair: AppPair, installed: Set<String>, mode: AppScopeMode, ticked: Set<String>): Boolean? {
        val apps = pair.apps.filter { it in installed }.ifEmpty { return null }
        return if (mode == AppScopeMode.Include) apps.any { it in ticked } else apps.all { it in ticked }
    }

    /** Every look at the installed apps. [offered]: the companions this was already decided for. */
    fun follow(installed: Set<String>, mode: AppScopeMode, ticked: Set<String>, blocked: Set<String>, offered: Set<String>): Follow {
        val result = ticked.toMutableSet()
        val decided = offered.toMutableSet()
        val toVpn = sortedSetOf<String>()
        for ((companion, pair) in byCompanion) {
            if (companion !in installed || companion in offered || companion in blocked) continue
            val tick = mustBeTicked(pair, installed, mode, ticked) ?: continue
            // «Only the chosen»: with none of the apps chosen there is nothing to decide yet, and a companion chosen alone stays.
            if (mode == AppScopeMode.Include && !tick) continue
            decided += companion
            if (tick == companion in ticked) continue
            if (tick) result += companion else result -= companion
            if (tick == (mode == AppScopeMode.Include)) toVpn += companion
        }
        return Follow(result.toSortedSet(), decided, toVpn)
    }

    /** The person ticked or cleared [app]: its companions go along at once; a companion ticked or cleared by hand is the person's own word. */
    fun afterChoice(app: String, on: Boolean, installed: Set<String>, mode: AppScopeMode, ticked: Set<String>, blocked: Set<String>, offered: Set<String>): Follow {
        val result = (if (on) ticked + app else ticked - app).toMutableSet()
        val pair = byApp[app] ?: return Follow(result.toSortedSet(), if (app in byCompanion) offered + app else offered, emptySet())
        val companions = pair.companions.filter { it in installed && it !in blocked }
        val tick = mustBeTicked(pair, installed + app, mode, result) ?: on
        if (tick) result += companions else if (!pair.ownUse) result -= companions.toSet()
        return Follow(result.toSortedSet(), offered + companions, emptySet())
    }

    /** The chosen app that brought [packageName] along; null: it is ticked for itself. */
    fun broughtBy(packageName: String, ticked: Set<String>): String? =
        if (packageName !in ticked) null else byCompanion[packageName]?.apps?.firstOrNull { it in ticked }
}
