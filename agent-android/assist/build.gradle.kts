// IT Inventory Remote Support: the companion app that lets IT control an Android device's screen during a remote
// assistance session (the agent streams the screen; this app performs IT's taps, swipes, keys and text through an
// accessibility service). Kept out of the agent so the agent itself declares no accessibility service.
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.itinventory.assist"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.itinventory.assist"
        minSdk = 24
        targetSdk = 35
        versionCode = (project.findProperty("versionCode") as String?)?.toInt() ?: 1
        versionName = (project.findProperty("versionName") as String?) ?: "1.0.0"
        resourceConfigurations += "en"
    }

    signingConfigs {
        create("release") {
            val keystorePath = System.getenv("MDM_RELEASE_STORE_FILE")
            if (keystorePath != null) {
                storeFile = file(keystorePath)
                storePassword = System.getenv("MDM_RELEASE_STORE_PASSWORD")
                keyAlias = System.getenv("MDM_RELEASE_KEY_ALIAS")
                keyPassword = System.getenv("MDM_RELEASE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            if (System.getenv("MDM_RELEASE_STORE_FILE") != null) signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
