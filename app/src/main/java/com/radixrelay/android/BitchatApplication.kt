package com.radixrelay.android

import android.app.Application
import com.radixrelay.android.net.NetworkMonitor
import com.radixrelay.android.nostr.NostrRelayManager
import com.radixrelay.android.nostr.RelayDirectory
import com.radixrelay.android.ui.theme.ThemePreferenceManager
import com.radixrelay.android.net.ArtiTorManager

/**
 * Main application class for bitchat Android
 */
class BitchatApplication : Application() {

    override fun onCreate() {
        super.onCreate()

        // Initialize Tor first so any early network goes over Tor
        try {
            val torProvider = ArtiTorManager.getInstance()
            torProvider.init(this)
        } catch (_: Exception){}

        // Initialize relay directory (loads assets/nostr_relays.csv)
        RelayDirectory.initialize(this)

        // Relay connections do not survive a change of network
        try {
            NetworkMonitor.start(this) { NostrRelayManager.shared.onNetworkChanged() }
        } catch (_: Exception) { }

        // Initialize LocationNotesManager dependencies early so sheet subscriptions can start immediately
        try { com.radixrelay.android.nostr.LocationNotesInitializer.initialize(this) } catch (_: Exception) { }

        // Initialize favorites persistence early so MessageRouter/NostrTransport can use it on startup
        try {
            com.radixrelay.android.favorites.FavoritesPersistenceService.initialize(this)
        } catch (_: Exception) { }

        // Warm up Nostr identity to ensure npub is available for favorite notifications
        try {
            com.radixrelay.android.nostr.NostrIdentityBridge.getCurrentNostrIdentity(this)
        } catch (_: Exception) { }

        // Initialize theme preference
        ThemePreferenceManager.init(this)

        // Initialize debug preference manager (persists debug toggles)
        try { com.radixrelay.android.ui.debug.DebugPreferenceManager.init(this) } catch (_: Exception) { }

        // Initialize Geohash Registries for persistence
        try {
            com.radixrelay.android.nostr.GeohashAliasRegistry.initialize(this)
            com.radixrelay.android.nostr.GeohashConversationRegistry.initialize(this)
        } catch (_: Exception) { }

        // Initialize mesh service preferences
        try { com.radixrelay.android.service.MeshServicePreferences.init(this) } catch (_: Exception) { }

        // Proactively start the foreground service to keep mesh alive
        try { com.radixrelay.android.service.MeshForegroundService.start(this) } catch (_: Exception) { }

        // TorManager already initialized above
    }
}
