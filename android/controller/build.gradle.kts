// The phone version of the PC controller (rc_controller/). AGP 9 compiles Kotlin itself.
plugins {
    id("com.android.application")
}

android {
    namespace = "com.rccar.controller"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.rccar.controller"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
    }

    // One committed debug key, so every CI build installs over the previous one.
    signingConfigs {
        getByName("debug") {
            storeFile = rootProject.file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    // Profiles and example macros come straight from the PC program, so both versions always
    // ship the same files. The PC help pages (help/) come along unused: the app shows its own,
    // src/main/assets/help_android/.
    sourceSets {
        getByName("main") {
            assets.directories.add("../../rc_controller/resources")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    // Only for the JVM unit tests; the app itself has no third-party dependencies.
    testImplementation("junit:junit:4.13.2")
}
