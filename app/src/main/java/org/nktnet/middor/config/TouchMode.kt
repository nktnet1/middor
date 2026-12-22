package org.nktnet.middor.config

import org.nktnet.middor.R

enum class TouchMode(val labelResId: Int) {
    REMAPPED(R.string.settings_touch_mode_remapped),
    BLOCKED(R.string.settings_touch_mode_blocked),
    PASSTHROUGH(R.string.settings_touch_mode_passthrough);

    val requiresAccessibility: Boolean
        get() = this != BLOCKED

    val requiresOverlayPermission: Boolean
        get() = this == BLOCKED
}
