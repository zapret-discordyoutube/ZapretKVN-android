package io.github.zapretkvn.android.tailnet

/** Where the Tailscale node of this phone stands. */
enum class TailnetPhase { Off, Starting, NeedsLogin, NeedsApproval, Running, Failed }

/** Another device of the tailnet: [name] is what a person types in the browser. */
data class TailnetDevice(val name: String, val address: String, val online: Boolean)

/** [loginUrl] is a one-time secret of the person: it is opened in the browser and never written to a log. */
data class TailnetState(
    val phase: TailnetPhase = TailnetPhase.Off,
    val loginUrl: String? = null,
    val network: String = "",
    val selfName: String = "",
    val selfAddress: String = "",
    val devices: List<TailnetDevice> = emptyList(),
) {
    override fun toString(): String = "TailnetState($phase, login=${loginUrl != null}, devices=${devices.size})"

    companion object {
        /** [backendState] are the words of Tailscale itself; StartFailed is ours (core patch 0052). */
        fun phaseOf(backendState: String): TailnetPhase = when (backendState) {
            "Running" -> TailnetPhase.Running
            "NeedsLogin" -> TailnetPhase.NeedsLogin
            "NeedsMachineAuth" -> TailnetPhase.NeedsApproval
            "StartFailed" -> TailnetPhase.Failed
            else -> TailnetPhase.Starting
        }
    }
}

/** The one notice «войдите снова»: only after a login that worked, only once until the next one. */
object TailnetLoginNotice {
    enum class Step { Remember, Notify }

    fun next(wasLoggedIn: Boolean, state: TailnetState): Step? = when {
        state.phase == TailnetPhase.Running && !wasLoggedIn -> Step.Remember
        // The link comes only when Tailscale really wants a login: a start without a network has none.
        state.phase == TailnetPhase.NeedsLogin && state.loginUrl != null && wasLoggedIn -> Step.Notify
        else -> null
    }
}

object TailnetNames {
    /** The name of this phone in the tailnet: a DNS label out of the model, «Pixel 8 Pro» is «pixel-8-pro-kvn». */
    fun hostname(model: String): String {
        val label = model.lowercase().map { if (it in 'a'..'z' || it in '0'..'9') it else '-' }.joinToString("").replace(Regex("-+"), "-").trim('-')
        return label.take(40).trimEnd('-').ifEmpty { "android" } + "-kvn"
    }

    /** A domain of the home network, in lower case without dots at the ends; null when it is not one. */
    fun domain(text: String): String? = text.trim().trim('.').lowercase()
        .takeIf { it.length in 1..253 && it.split('.').all { label -> LABEL.matches(label) } }

    /** The address of the name server: only one inside the tailnet, any other is not reached through it. */
    fun dnsAddress(text: String): String? {
        val value = text.trim().lowercase()
        if (value.startsWith("fd7a:115c:a1e0:")) return value.takeIf { it.all { c -> c in "0123456789abcdef:" } }
        val parts = value.split('.').map { part -> part.toIntOrNull()?.takeIf { it in 0..255 && part.length <= 3 } ?: return null }
        return value.takeIf { parts.size == 4 && parts[0] == 100 && parts[1] in 64..127 }
    }

    private val LABEL = Regex("[a-z0-9_]([a-z0-9_-]{0,61}[a-z0-9_])?")
}
