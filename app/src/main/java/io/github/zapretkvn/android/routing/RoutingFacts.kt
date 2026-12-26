package io.github.zapretkvn.android.routing

import io.github.zapretkvn.android.apps.AppScopeMode
import io.github.zapretkvn.android.apps.AppSelection
import io.github.zapretkvn.android.slots.OwnApps
import io.github.zapretkvn.android.slots.ServiceMode
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * How the person's routing is set up, in kinds and counts only: no site, package or server name is in it. Missing from the
 * diagnostics of the Gemini complaint (2026-12-22): without it "everything through the VPN" and "only the selected sites" look
 * the same in a report. The Windows twin is `Kvn.Slots.RoutingFacts`.
 */
object RoutingFacts {
    fun of(profileJson: String?, scope: AppSelection, services: Map<String, ServiceMode>): JsonObject = buildJsonObject {
        val seen = profileJson?.let { runCatching { RoutingConfigEditor.inspect(it) }.getOrNull() }
        put("preset", seen?.preset?.name ?: "unknown")
        if (seen != null) {
            put("own_rules", seen.rules.size)
            put("unknown_rules", seen.customRuleCount)
            put("remote_rule_sets", seen.remoteRuleSetCount)
        }
        put("apps_mode", scope.mode.name)
        put("apps_selected", if (scope.mode == AppScopeMode.Include) scope.allowedPackages.size else scope.blockedPackages.size)
        put("services", buildJsonObject { services.filterKeys { !OwnApps.isOwn(it) }.toSortedMap().forEach { (id, mode) -> put(id, mode.id) } })
        // The person's own apps by mode only: their ids hold a package name.
        put("own_apps", buildJsonObject { services.filterKeys(OwnApps::isOwn).values.groupingBy { it.id }.eachCount().toSortedMap().forEach { (mode, count) -> put(mode, count) } })
    }
}
