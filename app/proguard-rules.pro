# Works around a native crash in JIT-compiled OkHttp hostname parsing by keeping the IDN table out of that method.
-keep,allowobfuscation class okhttp3.internal.idn.** { <fields>; <methods>; }

# Kotlinx Serialization
-keepattributes *Annotation*,InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** { *** Companion; }
-keepclasseswithmembers class kotlinx.serialization.json.** { kotlinx.serialization.KSerializer serializer(...); }
-keep,includedescriptorclasses class ai.opencode.**$$serializer { *; }
-keepclassmembers class ai.opencode.** { *** Companion; }
-keepclasseswithmembers class ai.opencode.** { kotlinx.serialization.KSerializer serializer(...); }

# Firebase Auth & Firestore
-keepattributes Signature,EnclosingMethod
-keep class com.google.firebase.auth.** { *; }
-keep class com.google.firebase.firestore.** { *; }
-keepclassmembers class * {
    @com.google.firebase.firestore.PropertyName <fields>;
    @com.google.firebase.firestore.PropertyName <methods>;
}

# Credential Manager & Google Identity
-keep class androidx.credentials.** { *; }
-keep class com.google.android.libraries.identity.googleid.** { *; }

# AppAuth-Android
-keep class net.openid.appauth.** { *; }
-dontwarn net.openid.appauth.**

# Play Asset Delivery
-keep class com.google.android.play.core.assetpacks.** { *; }

# Local runtime & OpenCode MCP bridge classes
-keep class ai.opencode.app.runtime.** { *; }
-keep class ai.opencode.app.connectors.** { *; }
-keep class ai.opencode.server.connectors.** { *; }
