# Extensions are loaded reflectively from separate APKs at runtime, so keep
# the contract they implement against.
-keep interface com.ansu.anime.extension.api.** { *; }
-keep class com.ansu.anime.core.model.** { *; }

# kotlinx.serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** { *** Companion; }
-keepclasseswithmembers class kotlinx.serialization.json.** { kotlinx.serialization.KSerializer serializer(...); }
-keep,includedescriptorclasses class com.ansu.anime.**$$serializer { *; }
-keepclassmembers class com.ansu.anime.** { *** Companion; }
-keepclasseswithmembers class com.ansu.anime.** { kotlinx.serialization.KSerializer serializer(...); }

# CloudStream plugins call these libraries at runtime, so they must survive shrinking and renaming.
-keepattributes Signature, Exceptions, InnerClasses, EnclosingMethod
-keep class org.jsoup.** { public protected *; }
-keep class okhttp3.** { public protected *; }
-keep class okio.** { public protected *; }
-keep class kotlin.** { public protected *; }
-keep class kotlinx.coroutines.** { public protected *; }
-keep class kotlinx.serialization.** { public protected *; }
-keep class androidx.preference.** { public protected *; }
-keep class fi.iki.elonen.** { public protected *; }
-dontwarn fi.iki.elonen.**
-dontwarn org.jsoup.**

# OkHttp 5 / Okio reference optional platform classes that are not on Android.
-dontwarn okhttp3.internal.platform.**
-dontwarn okhttp3.internal.graal.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn kotlinx.serialization.**
-dontwarn com.oracle.svm.core.annotate.**
-dontwarn org.graalvm.nativeimage.**
-dontwarn java.lang.Module

# ExoPlayer creates HLS/DASH factories reflectively; without these the release build crashes with
# ClassNotFoundException: androidx.media3.exoplayer.hls.HlsMediaSource$Factory
-keep class androidx.media3.exoplayer.hls.** { *; }
-keep class androidx.media3.exoplayer.dash.** { *; }
-dontwarn androidx.media3.**

# Chromecast: the Cast framework reads this class by name from the manifest (a meta-data value, which shrinking does not see).
-keep class com.ansu.anime.cast.AnisuCastOptionsProvider { *; }

# CloudStream plugins (.cs3) are dex files loaded at runtime that call straight into the CloudStream library and
# the libraries it brings (nicehttp, Jackson, Rhino, NewPipe extractor...). Plain -keep,
# so R8 neither strips nor renames nor finalises anything a plugin might use.
-keep class com.lagradost.** { *; }
-keep class com.fasterxml.jackson.** { *; }
-keep class org.mozilla.javascript.** { *; }
-keep class org.schabi.newpipe.** { *; }
-keep class me.xdrop.fuzzywuzzy.** { *; }
-keep class com.google.gson.** { *; }
-keepclassmembers class * { @com.fasterxml.jackson.annotation.* *; }
-dontwarn com.lagradost.**
-dontwarn com.fasterxml.jackson.**
-dontwarn org.mozilla.javascript.**
-dontwarn javax.script.**
-dontwarn org.schabi.newpipe.**
-dontwarn java.beans.**
