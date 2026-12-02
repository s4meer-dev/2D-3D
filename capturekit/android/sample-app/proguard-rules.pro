# JNI: names are looked up from native code.
-keep class dev.capturekit.nativebridge.** { *; }
-keep class com.google.ai.edge.litert.** { *; }
-keep class org.tensorflow.lite.** { *; }
-keep class com.google.ar.core.** { *; }
-dontwarn com.google.auto.value.**
-dontwarn org.slf4j.**
