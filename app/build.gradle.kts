plugins {
    id("com.android.application")
}

android {
    namespace = "app.tono.camera"
    compileSdk = 36

    // JVM tests run merge code that logs: android.util.Log returns defaults there instead of throwing.
    testOptions { unitTests.isReturnDefaultValues = true }

    defaultConfig {
        applicationId = "app.tono.camera"
        minSdk = 29
        targetSdk = 36
        versionCode = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionName = "0.1.${System.getenv("GITHUB_RUN_NUMBER") ?: "0"}"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // Pixels are arm64. x86_64 too, so the end-to-end emulator runs the depth model and face
        // detection natively (under ARM translation one depth pass took 6 minutes); size is no concern.
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }

    // On-phone speed tests run against the real (release) build, signed with the same key.
    testBuildType = "release"

    signingConfigs {
        create("sideload") {
            // The repo is public, so builds people install are signed with a private key:
            // build.yml makes (first run) or decrypts tono-release.jks.enc with the TONO_SIGNING_PASSWORD secret.
            // Without it (local builds, test workflows) the old public test key is used,
            // which must never be published.
            val releaseKey = System.getenv("TONO_KEYSTORE")
            val releasePw = System.getenv("TONO_SIGNING_PASSWORD")
            if (!releaseKey.isNullOrEmpty() && !releasePw.isNullOrEmpty()) {
                storeFile = file(releaseKey)
                storePassword = releasePw
                keyAlias = "tono"
                keyPassword = releasePw
            } else {
                storeFile = file("tono-sideload.jks")
                storePassword = "tonocamera"
                keyAlias = "tono"
                keyPassword = "tonocamera"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("sideload")
        }
    }

    androidResources {
        // The depth model is memory-mapped straight from the APK.
        noCompress += "tflite"
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    val camerax = "1.7.0"
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-video:$camerax")
    implementation("androidx.camera:camera-view:$camerax")
    implementation("androidx.camera:camera-extensions:$camerax")
    implementation("androidx.camera.media3:media3-effect:1.0.0-alpha04")
    implementation("androidx.media3:media3-effect:1.8.0")
    implementation("androidx.media3:media3-common:1.8.0")

    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("androidx.activity:activity-ktx:1.11.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.4")
    implementation("androidx.exifinterface:exifinterface:1.4.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    // Runs the depth model for the lens styles (CPU, XNNPACK).
    implementation("org.tensorflow:tensorflow-lite:2.16.1")
    // Depth model on the Mali GPU when it matches the CPU (DepthEstimator).
    implementation("org.tensorflow:tensorflow-lite-gpu:2.16.1")
    implementation("org.tensorflow:tensorflow-lite-gpu-api:2.16.1")
    // On-device face detection (bundled model, no network) for face tracking.
    implementation("com.google.mlkit:face-detection:16.1.7")

    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test:rules:1.7.0")
    androidTestImplementation("androidx.test:core-ktx:1.7.0")
}
