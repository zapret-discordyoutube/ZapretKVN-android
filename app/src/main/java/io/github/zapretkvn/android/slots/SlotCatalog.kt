package io.github.zapretkvn.android.slots

import io.github.zapretkvn.android.slots.ai.AiSlot
import io.github.zapretkvn.android.slots.telegram.TelegramSlot
import io.github.zapretkvn.android.slots.youtube.YoutubeSlot

/** The slots that ship with the app; each service keeps its own data in its own folder. */
internal object SlotCatalog {
    /** [builtIn] with the user's pins applied; the `default` slot is the main selector and is never pinned here. */
    fun withPins(pins: Map<String, String>): List<SlotDefinition> =
        builtIn().map { slot -> slot.copy(pinned = SlotPins.forSlots(pins)[slot.id]) }

    /**
     * The slots of the services on a server of their own ([ownIds], owner 2026-12-18), in catalog order, with pins and country pools
     * applied; the person's own apps ([OwnApps], [ownApps] names them) after them, `default` last. This is what a session runs; [builtIn] stays the slot list of 0.6.4-0.6.116 for the old tests.
     */
    fun forServices(ownIds: Collection<String>, pins: Map<String, String>, pools: Map<String, List<String>> = emptyMap(), ownApps: Map<String, String> = emptyMap()): List<SlotDefinition> {
        val pinned = SlotPins.forSlots(pins)
        return (ServiceCatalog.all.filter { it.id in ownIds } + ownIds.filter(OwnApps::isOwn).map { OwnApps.spec(it, ownApps[OwnApps.packageOf(it)]) }).map { ServiceCatalog.definition(it, pinned[it.id], pools[it.id]) } +
            SlotDefinition(SlotIds.DEFAULT, "Everything else")
    }

    /** Built-in slots in match order; `default` is last and matches whatever is left. */
    fun builtIn(): List<SlotDefinition> = listOf(
        AiSlot.definition,
        YoutubeSlot.definition,
        TelegramSlot.definition,
        SlotDefinition(SlotIds.DEFAULT, "Everything else"),
    )
}
