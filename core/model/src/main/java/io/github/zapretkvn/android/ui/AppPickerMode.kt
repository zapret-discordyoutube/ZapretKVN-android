package io.github.zapretkvn.android.ui

enum class AppPickerMode {
    VpnScope,
    Blocked,

    /** Apps that see the home devices of Tailscale while their own internet stays outside the VPN. */
    Home,

    /** One app for the «Сервисы» tab: a server of its own. */
    Service,
}
