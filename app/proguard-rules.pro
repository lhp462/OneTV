# ==============================================================================
# OneTV Release R8 / ProGuard Rules (v2.0.0+)
# ==============================================================================

# Preserve stack trace line numbers & Kotlin metadata for CrashDiagnosticActivity
-keepattributes SourceFile,LineNumberTable,*Annotation*,Signature,InnerClasses,EnclosingMethod
-renamesourcefileattribute OneTV

# Keep JNI native methods everywhere (FFmpeg, Rust libonetv_dovi, etc.)
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# ------------------------------------------------------------------------------
# 1. Media3 + Jellyfin FFmpeg Audio Decoder (CRITICAL: Loaded via reflection!)
# ------------------------------------------------------------------------------
-keep class androidx.media3.decoder.ffmpeg.** { *; }
-keep class androidx.media3.exoplayer.hls.HlsMediaSource$Factory { *; }
-keep class androidx.media3.exoplayer.dash.DashMediaSource$Factory { *; }
-keep class androidx.media3.exoplayer.source.ProgressiveMediaSource$Factory { *; }
-keep class androidx.media3.exoplayer.audio.** { *; }
-keep class androidx.media3.exoplayer.mediacodec.** { *; }
-keep class androidx.media3.extractor.** { *; }
-dontwarn androidx.media3.**

# ------------------------------------------------------------------------------
# 2. OneTV Native JNI Bridge & @Serializable Models (Disk Caches & Emby Data)
# ------------------------------------------------------------------------------
-keep class com.onetv.core.player.dv.NativeDoviBridge { *; }
-keep class com.onetv.model.** { *; }
-keep class com.onetv.data.emby.EmbyCatalogItemDto { *; }
-keep class com.onetv.data.emby.EmbyCatalogItemDto$** { *; }
-keep class com.onetv.data.emby.EmbyCatalogPageDto { *; }
-keep class com.onetv.data.emby.EmbyCatalogPageDto$** { *; }
-keep class com.onetv.data.repo.HomeDashboardData { *; }
-keep class com.onetv.data.repo.HomeDashboardData$** { *; }
-keep class com.onetv.data.repo.HomeLibraryRow { *; }
-keep class com.onetv.data.repo.HomeLibraryRow$** { *; }
-keep class com.onetv.data.repo.ServerLibraryGroup { *; }
-keep class com.onetv.data.repo.ServerLibraryGroup$** { *; }

# Kotlinx Serialization general keep rules
-keepattributes RuntimeVisibleAnnotations,AnnotationDefault
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.onetv.**$$serializer { *; }
-keepclassmembers class com.onetv.** {
    *** Companion;
}
-keepclasseswithmembers class com.onetv.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# ------------------------------------------------------------------------------
# 3. Ktor Embedded LAN Portal Server (CIO) & Coroutines
# ------------------------------------------------------------------------------
-keep class io.ktor.server.cio.** { *; }
-keep class io.ktor.server.engine.** { *; }
-dontwarn io.ktor.**
-dontwarn kotlin.reflect.**
-dontwarn kotlinx.coroutines.**

# ------------------------------------------------------------------------------
# 4. SMBJ + BouncyCastle (SMB/LAN File Share Support)
# ------------------------------------------------------------------------------
-keep class com.hierynomus.security.** { *; }
-keep class com.hierynomus.smbj.auth.** { *; }
-keep class org.bouncycastle.jce.provider.** { *; }
-keep class org.bouncycastle.jcajce.provider.** { *; }
-dontwarn com.hierynomus.**
-dontwarn net.engio.**
-dontwarn org.bouncycastle.**

# ------------------------------------------------------------------------------
# 5. OkHttp, Okio, SLF4J, Coil, ZXing & Optional Desktop/JVM APIs
# ------------------------------------------------------------------------------
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
-dontwarn org.slf4j.**
-dontwarn ch.qos.**
-dontwarn org.codehaus.**
-dontwarn javax.annotation.**
-dontwarn javax.naming.**
-dontwarn java.lang.management.**
-dontwarn java.beans.**
-dontwarn java.awt.**
-dontwarn javax.swing.**
-dontwarn sun.misc.**
