plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.kameraios"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.kameraios"
        minSdk = 29
        targetSdk = 35
        versionCode = 4
        versionName = "3.1"
    }

    // Tanda tangan APK: LIFX Motion (satu kunci tetap supaya update antar-versi tidak perlu uninstall)
    signingConfigs {
        create("lifx") {
            storeFile = file("lifxmotion.jks")
            storeType = "pkcs12"
            storePassword = "lifxmotion"
            keyAlias = "lifxmotion"
            keyPassword = "lifxmotion"
        }
    }

    buildTypes {
        debug { signingConfig = signingConfigs.getByName("lifx") }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("lifx")
        }
    }
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
}

dependencies {
    val cameraX = "1.4.0"
    val media3 = "1.5.0"

    implementation(platform("androidx.compose:compose-bom:2024.10.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation("com.google.mlkit:segmentation-selfie:16.0.0-beta6")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")

    implementation("androidx.camera:camera-core:$cameraX")
    implementation("androidx.camera:camera-camera2:$cameraX")
    implementation("androidx.camera:camera-lifecycle:$cameraX")
    implementation("androidx.camera:camera-video:$cameraX")
    implementation("androidx.camera:camera-view:$cameraX")

    implementation("androidx.media3:media3-common:$media3")
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-ui:$media3")
    implementation("androidx.media3:media3-effect:$media3")
    implementation("androidx.media3:media3-transformer:$media3")

    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("io.coil-kt:coil-video:2.7.0")
}
