plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val youtubedlAndroidVersion = "0.18.1"

android {
    namespace = "com.vibesave.anime"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.vibesave.anime"
        minSdk = 24
        targetSdk = 35
        versionCode = 2
        versionName = "1.0.1"

        // Target modern 64-bit phones (arm64-v8a) and older 32-bit phones (armeabi-v7a)
        // Can pass -PabiFilter=arm64-v8a for a single slim APK build
        val requestedAbi = project.findProperty("abiFilter")?.toString()
        if (!requestedAbi.isNullOrBlank()) {
            ndk {
                abiFilters.addAll(requestedAbi.split(",").map { it.trim() })
            }
        }
    }

    splits {
        abi {
            val singleAbi = project.findProperty("abiFilter")?.toString()
            isEnable = singleAbi.isNullOrBlank()
            reset()
            include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = false
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            applicationIdSuffix = ""
        }
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        jniLibs {
            // Required by youtubedl-android so embedded Python/yt-dlp/FFmpeg extract properly
            useLegacyPackaging = true
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.webkit:webkit:1.11.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // Embedded local yt-dlp + Python + QuickJS + FFmpeg (100% zero backend!)
    implementation("io.github.junkfood02.youtubedl-android:library:$youtubedlAndroidVersion")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:$youtubedlAndroidVersion")

    // Google AdMob (Banner + Interstitial with official Test IDs in res/values/admob_ids.xml)
    implementation("com.google.android.gms:play-services-ads:23.6.0")
}
