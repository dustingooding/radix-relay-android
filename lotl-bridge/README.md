# lotl-bridge

Rust-to-Kotlin bridge for the [lotl](https://github.com/dustingooding/lotl) Signal Protocol library.

## Prerequisites

### One-Time Setup

1. **Install mise** (tool version manager)

   ```bash
   curl https://mise.run | sh
   ```

2. **Install all build tools**

   ```bash
   mise install
   mise run install-rust-android-targets
   mise run install-uniffi-bindgen
   ```

   This installs:

   - Rust 1.89.0 with Android targets
   - Java 17
   - uniffi-bindgen v0.31.0 (modern version with working CLI)

3. **Android SDK/NDK**

   - Install via Android Studio SDK Manager
   - Ensure NDK 27.2+ is installed
   - Set `ANDROID_HOME` environment variable

## Building

The module builds automatically when building the app:

```bash
./gradlew :lotl-bridge:build
```

This will:

1. Fetch lotl from Git (pinned to specific commit)
2. Build Rust library for all Android architectures
3. Generate Kotlin bindings via UniFFI
4. Package as Android library

## Architecture

```text
lotl-bridge/
├── src/
│   ├── lib.rs          # Rust wrapper providing sync API
│   ├── lotl.udl        # UniFFI interface definition
│   └── main/java/      # Generated Kotlin bindings (auto-generated)
├── Cargo.toml          # Rust dependencies (lotl pinned to git SHA)
└── build.gradle.kts    # Android + Rust build config
```

## Updating lotl Version

Edit `Cargo.toml` and update the `rev` field:

```toml
[dependencies]
lotl = { git = "https://github.com/dustingooding/lotl.git", rev = "new-sha-here", features = ["nostr"] }
```

Then run `./gradlew :lotl-bridge:clean :lotl-bridge:build`
