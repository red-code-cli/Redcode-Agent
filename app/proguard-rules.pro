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

# Play Asset Delivery
-keep class com.google.android.play.core.assetpacks.** { *; }

# Local runtime classes
-keep class ai.opencode.app.runtime.** { *; }
