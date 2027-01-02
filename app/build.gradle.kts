plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.cairotv.player"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.cairotv.player"
        minSdk = 23
        targetSdk = 35
        versionCode = 25
        versionName = "3.4"
    }

    signingConfigs {
        getByName("debug") {
            storeFile = file("cairotv.jks")
            storePassword = "cairotv2025"
            keyAlias = "cairotv"
            keyPassword = "cairotv2025"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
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

dependencies {
    implementation("com.github.TeamNewPipe:NewPipeExtractor:v0.24.4")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    val m3 = "1.5.1"
    implementation("androidx.media3:media3-exoplayer:$m3")
    implementation("androidx.media3:media3-exoplayer-hls:$m3")
    implementation("androidx.media3:media3-exoplayer-dash:$m3")
    implementation("androidx.media3:media3-exoplayer-rtsp:$m3")
    implementation("androidx.media3:media3-ui:$m3")

    implementation("org.videolan.android:libvlc-all:3.6.0")
    implementation("io.coil-kt:coil:2.7.0")
}
