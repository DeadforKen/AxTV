# Media3 / ExoPlayer
-keep class androidx.media3.** { *; }
-dontwarn androidx.media3.**

# Kotlin Coroutines
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}
-keep class kotlinx.coroutines.** { *; }
-dontwarn kotlinx.coroutines.**

# Kotlin stdlib metadata
-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod
-dontwarn kotlin.**
-dontwarn org.jetbrains.annotations.**

# ZXing
-keep class com.google.zxing.** { *; }
-dontwarn com.google.zxing.**

# org.json is part of the Android framework
-dontwarn org.json.**

# Conscrypt / platform classes sometimes referenced by media3
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# Keep app models used with org.json reflection-free parsing (explicit, cheap)
-keep class com.altv.tv.data.Channel { *; }
-keep class com.altv.tv.data.Playlist { *; }
