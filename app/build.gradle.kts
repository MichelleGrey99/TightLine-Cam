plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// GitHub Actions supplies these, so every build gets a higher version number automatically.
val runNumber = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
val repo = System.getenv("GITHUB_REPOSITORY") ?: ""

android {
    namespace = "com.tightline.cam"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.tightline.cam"
        minSdk = 26
        targetSdk = 35
        versionCode = runNumber
        versionName = "2.0.$runNumber"
        buildConfigField("String", "GITHUB_REPO", "\"$repo\"")
    }

    buildFeatures { buildConfig = true }

    // One fixed key, so every new build installs over the old one as an update.
    signingConfigs {
        create("release") {
            storeFile = file("tightline.jks")
            storePassword = "tightline123"
            keyAlias = "tightline"
            keyPassword = "tightline123"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
        debug {
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    val camerax = "1.4.1"
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.lifecycle:lifecycle-service:2.8.7")
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-video:$camerax")
    implementation("androidx.camera:camera-view:$camerax")
}
