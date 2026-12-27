plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val appVersion = "0.1.0"
val commit: String = providers.exec {
    commandLine("git", "rev-parse", "--short", "HEAD")
    isIgnoreExitValue = true
}.standardOutput.asText.get().trim().ifEmpty { "unknown" }

android {
    namespace = "com.rustshell.client"
    compileSdk = 35
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "com.rustshell.client"
        // Android 8.0, as in rust-rdp.
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        // The commit it was built from, shown on the start screen and in the
        // APK's file name, so a phone's installed build and a file lying
        // around can both be matched to the source at a glance.
        versionName = "$appVersion ($commit)"
    }

    // One APK per ABI: phones and DeX need arm64-v8a, x86_64 is for the emulator.
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "x86_64")
            isUniversalApk = false
        }
    }

    // Compress librustshell.so inside the APK; it is extracted at install time.
    packaging {
        jniLibs.useLegacyPackaging = true
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Signed with the debug key so a release build can be side-loaded
            // straight away; replace with a real key before distributing.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

// Build the Rust core with cargo-ndk before every Android build, so
// `./gradlew assembleDebug` is the only command needed. The release profile
// is used even for debug APKs: an unoptimized terminal is slow on a phone.
// Gradle's daemon does not inherit the login shell's PATH, so rustup's cargo
// is usually invisible to it; look in rustup's default location first.
val cargo: String = File(System.getProperty("user.home"), ".cargo/bin/cargo")
    .takeIf { it.canExecute() }?.absolutePath ?: "cargo"

val cargoBuild by tasks.registering(Exec::class) {
    workingDir = rootProject.file("rust")
    commandLine(
        cargo, "ndk",
        "-t", "arm64-v8a",
        "-t", "x86_64",
        "--platform", "26",
        "-o", project.file("src/main/jniLibs").absolutePath,
        "build", "--release",
    )
    environment("ANDROID_NDK_HOME", android.ndkDirectory.absolutePath)
    // cargo-ndk is itself a cargo subcommand living next to cargo.
    environment("PATH", File(cargo).parent + File.pathSeparator + System.getenv("PATH"))
}
tasks.named("preBuild") { dependsOn(cargoBuild) }

// rust-shell-0.1.0-e2d0a02-arm64-v8a-release.apk rather than app-arm64-v8a-release.apk.
@Suppress("DEPRECATION")
android.applicationVariants.all {
    val variant = this
    outputs.all {
        val output = this as com.android.build.gradle.internal.api.BaseVariantOutputImpl
        val abi = output.filters.find { it.filterType == "ABI" }?.identifier
        output.outputFileName = listOfNotNull("rust-shell", appVersion, commit, abi, variant.buildType.name)
            .joinToString("-") + ".apk"
    }
}
