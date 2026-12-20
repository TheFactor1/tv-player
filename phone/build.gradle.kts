plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

// The phone side of the companion: finds the TV on the home Wi-Fi, connects with one OK on the TV,
// and shows what's playing in a notification. No libraries beyond the platform.
android {
    namespace = "com.thefactor1.player.phone"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.thefactor1.player.phone"
        minSdk = 26
        targetSdk = 36
        versionCode = 6
        versionName = "1.5"
    }

    signingConfigs {
        // Same key as the TV app when CI provides one, otherwise the debug key.
        create("release") {
            val path = System.getenv("SIGNING_KEYSTORE_PATH")
            if (path != null) {
                storeFile = file(path)
                storePassword = System.getenv("SIGNING_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("SIGNING_KEY_ALIAS")
                keyPassword = System.getenv("SIGNING_KEY_PASSWORD")
            } else {
                initWith(getByName("debug"))
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("release")
        }
        debug {
            applicationIdSuffix = ".debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    jvmToolchain(17)
}

// Every dependency, direct or not, is pinned in gradle.lockfile (and its checksum in
// gradle/verification-metadata.xml): a changed or substituted artifact fails the build.
// After changing a dependency: gradlew :<module>:dependencies --write-locks, then the metadata step.
dependencyLocking {
    lockAllConfigurations()
}

dependencies {
    testImplementation(libs.junit)
}
