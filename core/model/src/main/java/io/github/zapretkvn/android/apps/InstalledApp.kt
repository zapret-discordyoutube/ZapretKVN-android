package io.github.zapretkvn.android.apps

data class InstalledApp(
    val packageName: String,
    val label: String,
    val system: Boolean,
    val enabled: Boolean,
    val suggestion: String? = null,
    /** Installed from a file, not by a store, may use the network and is no VPN client itself: it can be the client of a home server. */
    val sideloaded: Boolean = false,
)
