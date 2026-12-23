import java.security.KeyStore
import java.security.MessageDigest

plugins {
    id("com.android.application")
    kotlin("android")
    id("org.jetbrains.kotlin.plugin.compose")
    kotlin("plugin.serialization")
}

android {
    namespace = "com.onetv"
    compileSdk = 36
    buildToolsVersion = "36.1.0"

    defaultConfig {
        applicationId = "com.onetv.player"
        minSdk = 26
        targetSdk = 36
        versionCode = 248
        versionName = "2.4.8"

        // Package only real Android TV ARM ABIs matching libonetv_dovi.so (strips ~2.95 MB unused x86/x86_64 FFmpeg .so)
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "/META-INF/INDEX.LIST"
            excludes += "/META-INF/io.netty.versions.properties"
            excludes += "META-INF/DEPENDENCIES"
            excludes += "META-INF/BCKEY.DSA"
            excludes += "META-INF/BCKEY.SF"
            excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
            excludes += "DebugProbesKt.bin"
            excludes += "org/fusesource/jansi/internal/native/Windows/**"
        }
    }

    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    val envKeystorePath = System.getenv("ONETV_KEYSTORE_PATH")?.takeIf { it.isNotBlank() }
    val resolvedKeystoreFile = if (envKeystorePath != null) {
        file(envKeystorePath)
    } else {
        file("onetv-release-compat.keystore")
    }
    val hasReleaseKeystore = resolvedKeystoreFile.exists()

    signingConfigs {
        if (hasReleaseKeystore) {
            create("oneTvRelease") {
                storeFile = resolvedKeystoreFile
                storePassword = System.getenv("ONETV_KEYSTORE_PASSWORD")?.takeIf { it.isNotBlank() } ?: "android"
                keyAlias = System.getenv("ONETV_KEY_ALIAS")?.takeIf { it.isNotBlank() } ?: "androiddebugkey"
                keyPassword = System.getenv("ONETV_KEY_PASSWORD")?.takeIf { it.isNotBlank() } ?: "android"
            }
        }
    }

    val resolvedReleaseSigning = signingConfigs.findByName("oneTvRelease")
    val verifyReleaseKey = tasks.register("verifyOneTvReleaseKey") {
        doLast {
            check(resolvedKeystoreFile.isFile) { "Release signing key missing; refusing unsigned/debug release" }
            val config = signingConfigs.getByName("oneTvRelease")
            val store = KeyStore.getInstance(resolvedKeystoreFile, config.storePassword!!.toCharArray())
            val certificate = requireNotNull(store.getCertificate(config.keyAlias)) { "Missing release alias" }
            val digest = MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
                .joinToString("") { "%02x".format(it) }
            check(digest == rootProject.file("release-cert.sha256").readText().trim()) { "Unexpected release signing certificate" }
        }
    }
    tasks.matching { it.name == "preReleaseBuild" }.configureEach { dependsOn(verifyReleaseKey) }

    buildTypes {
        getByName("debug") {
            if (resolvedReleaseSigning != null) signingConfig = resolvedReleaseSigning
        }
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = resolvedReleaseSigning
        }
    }
}

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")

    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.4")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")

    // AndroidX Compose BOM 2026.03.01 -> Compose UI/Foundation 1.10.5 (Pausable Composition + LazyLayoutCacheWindow + TV focus optimizations)
    val composeBom = platform("androidx.compose:compose-bom:2026.03.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.compose.runtime:runtime")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")

    val media3Version = "1.9.2"
    implementation("androidx.media3:media3-common:$media3Version")
    implementation("androidx.media3:media3-exoplayer:$media3Version")
    implementation("androidx.media3:media3-exoplayer-hls:$media3Version")
    implementation("androidx.media3:media3-exoplayer-dash:$media3Version")
    implementation("androidx.media3:media3-datasource-okhttp:$media3Version")
    implementation("androidx.media3:media3-extractor:$media3Version")
    implementation("androidx.media3:media3-session:$media3Version")
    implementation("org.jellyfin.media3:media3-ffmpeg-decoder:1.9.0+1")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    val ktorVersion = "2.3.12"
    implementation("io.ktor:ktor-server-core:$ktorVersion")
    implementation("io.ktor:ktor-server-cio:$ktorVersion")

    implementation("org.slf4j:slf4j-nop:2.0.9")

    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("com.google.zxing:core:3.5.3")
    implementation("com.hierynomus:smbj:0.14.0") {
        // Avoid colliding with Android 9 bootclasspath org.bouncycastle classes on startup
        exclude(group = "org.bouncycastle", module = "bcprov-jdk18on")
    }
    implementation("org.bouncycastle:bcprov-jdk15to18:1.70")

    testImplementation("junit:junit:4.13.2")
}
