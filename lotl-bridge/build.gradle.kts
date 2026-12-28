plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.radixrelay.lotl"
    compileSdk = 35

    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    kotlinOptions {
        jvmTarget = "1.8"
    }

    lint {
        disable += "NewApi"
    }

    ndkVersion = "27.2.12479018"
}

val jniLibsDir = layout.buildDirectory.dir("rustJniLibs")
val androidAbis = listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")

android.sourceSets.getByName("main").jniLibs.srcDir(jniLibsDir)

val cargoBuild = tasks.register<Exec>("cargoBuild") {
    description = "Build the Rust library for every Android architecture"
    group = "rust"
    dependsOn("checkRustTools")

    inputs.files("Cargo.toml", "Cargo.lock", "build.rs")
    inputs.files("src/lib.rs", "src/unread.rs", "src/lotl.udl").withPropertyName("rustSources")
    outputs.dir(jniLibsDir)

    environment("ANDROID_NDK_HOME", android.ndkDirectory.absolutePath)
    commandLine(
        listOf("cargo", "ndk", "--platform", "26") +
            androidAbis.flatMap { listOf("--target", it) } +
            listOf("--output-dir", jniLibsDir.get().asFile.absolutePath) +
            listOf("build", "--release", "--locked")
    )
}

tasks.named("preBuild").configure {
    dependsOn("generateUniffiBindings")
}

tasks.matching { it.name.matches(Regex("merge.*JniLibFolders")) }.configureEach {
    dependsOn(cargoBuild)
}

tasks.register("checkRustTools") {
    description = "Verify required Rust tools are installed"
    group = "verification"

    doLast {
        val tools = mapOf(
            "cargo" to "Run: mise install",
            "cargo-ndk" to "Run: mise run install-cargo-ndk",
            "uniffi-bindgen" to "Run: mise run install-uniffi-bindgen"
        )

        tools.forEach { (tool, instruction) ->
            val result = project.exec {
                commandLine("sh", "-c", "command -v $tool")
                isIgnoreExitValue = true
            }
            if (result.exitValue != 0) {
                throw GradleException("Missing required tool: $tool\nInstall: $instruction")
            }
        }
    }
}

tasks.register<Exec>("generateUniffiBindings") {
    description = "Generate Kotlin bindings from UniFFI"
    group = "rust"
    dependsOn("checkRustTools")

    val outDir = file("src/main/java")
    val udlFile = file("src/lotl.udl")

    inputs.files(udlFile, "uniffi.toml")
    outputs.dir(outDir)

    doFirst {
        outDir.mkdirs()
    }

    commandLine(
        "uniffi-bindgen",
        "generate",
        "--language", "kotlin",
        "--config", file("uniffi.toml").absolutePath,
        "--out-dir", outDir.absolutePath,
        udlFile.absolutePath
    )
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    dependsOn("generateUniffiBindings")
}

val buildHostLibrary = tasks.register<Exec>("buildHostLibrary") {
    description = "Build the Rust library for this machine, so unit tests can load it"
    group = "rust"
    commandLine("cargo", "build", "--locked")
}

val testRust = tasks.register<Exec>("testRust") {
    description = "Run the tests that are written in Rust"
    group = "verification"
    environment("RUST_MIN_STACK", 4 * 1024 * 1024)
    commandLine("cargo", "test", "--locked", "--lib")
}

tasks.withType<Test>().configureEach {
    dependsOn(buildHostLibrary, testRust)
    systemProperty("jna.library.path", file("target/debug").absolutePath)
    // Unoptimized post-quantum crypto overflows the default 1 MB stack; release builds need far less
    jvmArgs("-Xss4m")
}

dependencies {
    implementation("net.java.dev.jna:jna:5.14.0@aar")
    testImplementation("net.java.dev.jna:jna:5.14.0")
    testImplementation(libs.junit)
}
