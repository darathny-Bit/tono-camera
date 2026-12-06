import java.net.URI
import java.security.MessageDigest
import java.util.zip.ZipInputStream

plugins {
    id("com.android.application")
}

/**
 * Fetches the depth model the lens styles use (Depth Anything V2 small, about 99 MB) and packs
 * it into the app's assets. It is too big to keep in the repository. The file is checked
 * against a known SHA-256, so a changed download fails the build instead of shipping.
 */
abstract class FetchDepthModel : DefaultTask() {
    @get:Input abstract val url: Property<String>
    @get:Input abstract val sha256: Property<String>
    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction
    fun fetch() {
        val target = outputDir.get().file("depth_anything_v2.tflite").asFile
        fun hash(f: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            f.inputStream().use { input ->
                val buf = ByteArray(1 shl 16)
                while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
        if (target.exists() && hash(target) == sha256.get()) return
        target.parentFile.mkdirs()
        var found = false
        ZipInputStream(URI(url.get()).toURL().openStream().buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.name.endsWith(".tflite")) {
                    target.outputStream().use { zip.copyTo(it) }
                    found = true
                    break
                }
            }
        }
        if (!found) throw GradleException("No .tflite file in ${url.get()}")
        val got = hash(target)
        if (got != sha256.get()) {
            target.delete()
            throw GradleException("Depth model checksum mismatch: got $got")
        }
    }
}

val fetchDepthModel = tasks.register<FetchDepthModel>("fetchDepthModel") {
    url.set("https://qaihub-public-assets.s3.us-west-2.amazonaws.com/qai-hub-models/models/depth_anything_v2/releases/v0.67.0/depth_anything_v2-tflite-float.zip")
    sha256.set("5cdbc0346c854ddb7033c25b2831dd3ad70398c0148e9c0a70ec30e1786ef03d")
    outputDir.set(layout.buildDirectory.dir("generated/depthModel"))
}

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(fetchDepthModel, FetchDepthModel::outputDir)
    }
}

android {
    namespace = "app.tono.camera"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.tono.camera"
        minSdk = 29
        targetSdk = 36
        versionCode = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionName = "0.1.${System.getenv("GITHUB_RUN_NUMBER") ?: "0"}"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // Pixels are arm64; leaving out x86 and 32-bit ARM libraries keeps the download small.
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    // On-phone speed tests run against the real (release) build, signed with the same key.
    testBuildType = "release"

    signingConfigs {
        create("sideload") {
            // Test key kept in the repo so every build installs over the last one.
            storeFile = file("tono-sideload.jks")
            storePassword = "tonocamera"
            keyAlias = "tono"
            keyPassword = "tonocamera"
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

    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test:rules:1.7.0")
    androidTestImplementation("androidx.test:core-ktx:1.7.0")
}
