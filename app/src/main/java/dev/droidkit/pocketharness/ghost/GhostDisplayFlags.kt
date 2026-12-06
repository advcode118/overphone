package dev.droidkit.pocketharness.ghost

internal object GhostDisplayFlags {
    const val PUBLIC = 1 shl 0
    const val OWN_CONTENT_ONLY = 1 shl 3
    const val SUPPORTS_TOUCH = 1 shl 6
    const val DESTROY_CONTENT_ON_REMOVAL = 1 shl 8
    const val TRUSTED = 1 shl 10
    const val TOUCH_FEEDBACK_DISABLED = 1 shl 13
    const val OWN_FOCUS = 1 shl 14
    const val STEAL_TOP_FOCUS_DISABLED = 1 shl 16

    const val TRUSTED_INTERACTIVE =
        PUBLIC or
            OWN_CONTENT_ONLY or
            SUPPORTS_TOUCH or
            DESTROY_CONTENT_ON_REMOVAL or
            TRUSTED or
            TOUCH_FEEDBACK_DISABLED or
            OWN_FOCUS or
            STEAL_TOP_FOCUS_DISABLED

    const val PUBLIC_UNTRUSTED_INTERACTIVE =
        PUBLIC or
            OWN_CONTENT_ONLY or
            SUPPORTS_TOUCH or
            DESTROY_CONTENT_ON_REMOVAL or
            TOUCH_FEEDBACK_DISABLED
}
