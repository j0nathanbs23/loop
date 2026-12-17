plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "dev.tikplayer"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.tikplayer"
        minSdk = 33
        targetSdk = 35
        versionCode = 23
        versionName = "0.1-m0.23"

        // S20 FE is arm64-v8a. Building one ABI keeps the yt-dlp/python native
        // payload from tripling the APK size.
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    buildTypes {
        debug {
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

    buildFeatures {
        compose = true
    }

    // The share-link tests run on the JVM. unwrap() reads query parameters
    // through android.net.Uri, so Robolectric supplies the real implementation
    // instead of the stub that throws "not mocked".
    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }

    // youtubedl-android ships a python binary + yt-dlp payload in jniLibs and
    // needs them extracted to disk at install time.
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.10.01")
    implementation(composeBom)

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // Bare ExoPlayer for the M0 playback check.
    implementation("androidx.media3:media3-exoplayer:1.5.1")
    implementation("androidx.media3:media3-ui:1.5.1")

    // yt-dlp + bundled python.
    val youtubedl = "0.18.1"
    implementation("io.github.junkfood02.youtubedl-android:library:$youtubedl")
    // ffmpeg: TikTok/Instagram/Facebook serve muxed mp4, but YouTube serves
    // video and audio separately, so merging is required for a playable file.
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:$youtubedl")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
}
