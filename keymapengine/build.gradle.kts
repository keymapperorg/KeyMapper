import java.util.Properties

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.jlleitschuh.gradle.ktlint)
    alias(libs.plugins.mozilla.rust.android)
    alias(libs.plugins.google.protobuf)
}

android {
    namespace = "io.github.sds100.keymapper.keymapengine"
    compileSdk = libs.versions.compile.sdk.get().toInt()

    // Keep in sync with the evdev module and CI workflows.
    ndkVersion = "27.3.13750724"

    defaultConfig {
        minSdk = libs.versions.min.sdk.get().toInt()
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    kotlinOptions {
        jvmTarget = "11"
    }
}

// The Rust side generates its types from the same schema, see jni/build.rs.
protobuf {
    protoc {
        artifact = "com.google.protobuf:protoc:${libs.versions.protobuf.asProvider().get()}"
    }
    generateProtoTasks {
        all().forEach { task ->
            task.builtins {
                create("java") {
                    option("lite")
                }
            }
        }
    }
}

dependencies {
    implementation(libs.protobuf.javalite)

    testImplementation(libs.junit)
}

// Specify path to rustc and cargo in local.properties, see the evdev module.
cargo {
    val isDebug = gradle.startParameter.taskNames.any { it.lowercase().contains("debug") }

    module = "src/main/rust/keymap_engine"
    libname = "keymap_engine"
    targets = if (isDebug) {
        // Only building for one target saves some time when developing
        listOf("arm64")
    } else {
        listOf("arm", "arm64", "x86", "x86_64")
    }

    // See https://github.com/mozilla/rust-android-gradle/issues/38
    profile = if (isDebug) {
        "debug"
    } else {
        "release"
    }
}

// Build the engine for this computer so that unit tests in any module can load it.
tasks.register<Exec>("buildHostEngine") {
    val localProperties = Properties().apply {
        val file = rootProject.file("local.properties")

        if (file.exists()) {
            file.inputStream().use { load(it) }
        }
    }

    workingDir = file("src/main/rust/keymap_engine")
    commandLine(
        localProperties.getProperty("rust.cargoCommand") ?: "cargo",
        "build",
        "--package",
        "main",
    )
}

// Must come after all tasks above, otherwise gradle syncing fails.
// Run cargo build when the files change.
// See https://github.com/mozilla/rust-android-gradle/issues/166
tasks.whenTaskAdded {
    if (name == "mergeDebugJniLibFolders" || name == "mergeReleaseJniLibFolders") {
        outputs.upToDateWhen { false }

        dependsOn("cargoBuild")
    }
}
