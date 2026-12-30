# IntentGuard ProGuard rules
-keepattributes *Annotation*
-keep class kotlinx.serialization.** { *; }
-keepclassmembers class com.intentguard.app.engine.** { *; }
