package com.radixrelay.android.lotl

import uniffi.lotl.NostrConfig

/** Values shared with the Radix Relay desktop app. Changing one stops the apps from talking. */
object RadixProtocol {
    const val FINGERPRINT_SALT = "radix-identity-fingerprint"
    const val FINGERPRINT_PREFIX = "RDX:"
    const val BUNDLE_TAG = "radix_prekey_bundle_v1"

    /** Desktop release whose protocol we speak, which differs from this app's own version */
    const val VERSION = "0.5.0"

    val NOSTR_CONFIG = NostrConfig(
        derivationContext = "radix_relay_nostr_derivation",
        bundleTag = BUNDLE_TAG
    )
}
