package com.aircontrol.data.model

import com.aircontrol.accessibility.GestureAction

/**
 * Represents a single gesture trigger and its mapped action.
 */
data class GestureMapEntry(
    val key: String,
    val label: String,
    val action: GestureAction,
)

/**
 * Versioned gesture map configuration.
 * Schema version allows migration when new gesture triggers are added.
 */
data class GestureMapConfig(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val entries: List<GestureMapEntry> = defaultEntries(),
) {
    companion object {
        const val CURRENT_SCHEMA_VERSION = 5

        fun defaultEntries(): List<GestureMapEntry> = listOf(
            GestureMapEntry("swipe_left", "Swipe Left", GestureAction.SCROLL_LEFT),
            GestureMapEntry("swipe_right", "Swipe Right", GestureAction.SCROLL_RIGHT),
            GestureMapEntry("swipe_up", "Swipe Up", GestureAction.SCROLL_UP),
            GestureMapEntry("swipe_down", "Swipe Down", GestureAction.SCROLL_DOWN),
            GestureMapEntry("pose_pinch", "Pinch", GestureAction.TAP),
            GestureMapEntry("pose_pointing", "Pointing", GestureAction.NONE),
            GestureMapEntry("pose_victory", "Victory", GestureAction.MEDIA_PLAY_PAUSE),
            GestureMapEntry("pose_thumb_up", "Thumb Up", GestureAction.VOLUME_UP),
            GestureMapEntry("pose_thumb_down", "Thumb Down", GestureAction.VOLUME_DOWN),
            // Phase 2 gesture: three-finger pose -> VOLUME_UP. The pose and the
            // action both already existed (the dispatcher resolves the key
            // generically as "pose_three_fingers"); this entry makes the
            // gesture visible/mappable in the gesture map and gives it the
            // spec'd default. Schema bump so migrate() adds it to existing
            // installs while preserving user customizations.
            // Fix (verified G5): unbound by default — relaxed/transitional
            // hands read as three extended fingers; no destructive surprise.
            GestureMapEntry("pose_three_fingers", "Three Fingers", GestureAction.NONE),
            GestureMapEntry("pose_pinch_hold", "Pinch Hold (Drag)", GestureAction.DRAG),
            GestureMapEntry("palm_home", "Palm (Hold)", GestureAction.HOME),
        )

        /**
         * Migrates an old config to the current schema.
         * Adds any new entries that don't exist in the old config.
         * Removes entries that no longer exist in the default set.
         */
        fun migrate(oldConfig: GestureMapConfig): GestureMapConfig {
            if (oldConfig.schemaVersion > CURRENT_SCHEMA_VERSION) return oldConfig
            val defaults = defaultEntries()
            val defaultKeys = defaults.map { it.key }.toSet()
            val existingByKey = LinkedHashMap<String, GestureMapEntry>(oldConfig.entries.size)
            var hasDuplicates = false
            for (entry in oldConfig.entries) {
                if (existingByKey.containsKey(entry.key)) {
                    hasDuplicates = true
                } else {
                    existingByKey[entry.key] = entry
                }
            }
            if (oldConfig.schemaVersion == CURRENT_SCHEMA_VERSION &&
                !hasDuplicates &&
                existingByKey.keys == defaultKeys
            ) {
                return oldConfig
            }

            val result = defaults.map { default ->
                existingByKey[default.key]?.copy(label = default.label) ?: default
            }

            return GestureMapConfig(
                schemaVersion = CURRENT_SCHEMA_VERSION,
                entries = result,
            )
        }
    }
}
