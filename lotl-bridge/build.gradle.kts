plugins {
    id("com.android.library")
    id("org.mozilla.rust-android-gradle.rust-android") version "0.9.4"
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

    lint {
        disable += "NewApi"
    }

    ndkVersion = "27.2.12479018"
}

cargo {
    module = "."
    libname = "lotl_bridge"
    targets = listOf("arm64", "x86_64", "arm", "x86")
    profile = "release"
    pythonCommand = "python3"
}

afterEvaluate {
    android.libraryVariants.all {
        val buildTask = tasks.named("cargoBuild")
        val variantName = name.replaceFirstChar { it.uppercase() }
        tasks.named("merge${variantName}JniLibFolders") {
            dependsOn(buildTask)
        }
    }
}

tasks.register("checkRustTools") {
    description = "Verify required Rust tools are installed"
    group = "verification"

    doLast {
        val tools = mapOf(
            "cargo" to "Run: mise install",
            "uniffi-bindgen" to "Run: mise install"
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
    dependsOn("checkRustTools", "cargoBuild")

    val outDir = file("src/main/java")
    val udlFile = file("src/lotl.udl")
    val libFile = file("target/aarch64-linux-android/release/liblotl_bridge.so")

    inputs.file(udlFile)
    outputs.dir(outDir)

    doFirst {
        outDir.mkdirs()
    }

    commandLine(
        "uniffi-bindgen",
        "generate",
        "--language", "kotlin",
        "--out-dir", outDir.absolutePath,
        udlFile.absolutePath
    )
}

tasks.named("preBuild").configure {
    dependsOn("generateUniffiBindings")
}

dependencies {
    implementation("net.java.dev.jna:jna:5.14.0@aar")
}
