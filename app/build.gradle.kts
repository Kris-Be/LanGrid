plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.github.krisbe.langrid"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.krisbe.langrid"
        minSdk = 26
        targetSdk = 35
        versionCode = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionName = "1.0." + (System.getenv("GITHUB_RUN_NUMBER") ?: "0")
    }

    // Release signing key comes from CI secrets (never stored in the repo).
    // Without it (forks, local builds) only debug builds are made.
    val ksPath: String? = System.getenv("SIGNING_KEYSTORE_FILE")
    signingConfigs {
        if (ksPath != null) {
            create("release") {
                storeFile = file(ksPath)
                storePassword = System.getenv("SIGNING_PASSWORD")
                keyAlias = "langrid"
                keyPassword = System.getenv("SIGNING_PASSWORD")
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            if (ksPath != null) signingConfig = signingConfigs.getByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    // The port probe deliberately accepts self-signed certificates (home devices).
    lint {
        disable += setOf("TrustAllX509TrustManager", "BadHostnameVerifier", "CustomX509TrustManager")
    }
}
