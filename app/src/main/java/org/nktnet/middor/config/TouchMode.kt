package org.nktnet.middor.config

import org.nktnet.middor.R

enum class TouchMode(val labelResId: Int, val descriptionResId: Int) {
    REMAPPED(R.string.settings_touch_mode_remapped, R.string.settings_touch_mode_remapped_info),
    BLOCKED(R.string.settings_touch_mode_blocked, R.string.settings_touch_mode_blocked_info),
    PASSTHROUGH(R.string.settings_touch_mode_passthrough, R.string.settings_touch_mode_passthrough_info);

    val requiresAccessibility: Boolean
        get() = this != BLOCKED

    val requiresOverlayPermission: Boolean
        get() = this == BLOCKED
}
