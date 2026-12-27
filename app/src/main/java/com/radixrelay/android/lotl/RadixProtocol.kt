package com.radixrelay.android.lotl

import uniffi.lotl.NostrConfig

/** Values shared with the Radix Relay desktop app. Changing one stops the apps from talking. */
object RadixProtocol {
    const val FINGERPRINT_SALT = "radix-identity-fingerprint"
    const val FINGERPRINT_PREFIX = "RDX:"
    const val BUNDLE_TAG = "radix_prekey_bundle_v1"

    /** Desktop release whose protocol we speak, which differs from this app's own version */
    const val VERSION = "0.6.0"

    /** Older releases cannot read gift-wrapped messages */
    private val MINIMUM_BUNDLE_VERSION = listOf(0, 6, 0)

    fun isCompatible(version: String): Boolean {
        val match = VERSION_PATTERN.matchEntire(version) ?: return false
        val parts = match.groupValues.drop(1).map { it.toIntOrNull() ?: return false }
        val difference = parts.zip(MINIMUM_BUNDLE_VERSION) { part, minimum -> part.compareTo(minimum) }
            .firstOrNull { it != 0 } ?: 0
        return difference >= 0
    }

    /** Accepts a fingerprint as people type or paste it, or returns null if it is not a whole one */
    fun parseFingerprint(input: String): String? {
        val hex = input.trim().lowercase().removePrefix(FINGERPRINT_PREFIX.lowercase())
        return if (FINGERPRINT_PATTERN.matches(hex)) FINGERPRINT_PREFIX + hex else null
    }

    private val FINGERPRINT_PATTERN = Regex("[0-9a-f]{64}")
    private val VERSION_PATTERN = Regex("""(\d+)\.(\d+)\.(\d+)""")

    val NOSTR_CONFIG = NostrConfig(
        derivationContext = "radix_relay_nostr_derivation",
        bundleTag = BUNDLE_TAG
    )
}
