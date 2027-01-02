plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Release signing comes from CI secrets (env vars). Without them the release
// build falls back to the debug key so local/CI builds still succeed.
val keystorePath: String? = System.getenv("KEYSTORE_PATH")
val hasReleaseKey = !keystorePath.isNullOrEmpty() && File(keystorePath).exists()

android {
    namespace = "com.nahid.dokaanerhisaab"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.nahid.dokaanerhisaab"
        minSdk = 28
        // Sync write key injected from CI secret; empty in local builds.
        buildConfigField("String", "SYNC_KEY", "\"${System.getenv("SYNC_KEY") ?: ""}\"")
        buildConfigField("String", "SYNC_URL", "\"https://dokan.techmission.store/api.php\"")
        targetSdk = 35
        versionCode = 23
        versionName = "1.5.17"
    }

    if (hasReleaseKey) {
        signingConfigs {
            create("release") {
                storeFile = file(keystorePath!!)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
                storeType = "PKCS12"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (hasReleaseKey) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.2")
}
