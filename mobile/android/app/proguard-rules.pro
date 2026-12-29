# Keep MediaPipe LiteRT native bindings, Vosk/JNA, Keystore crypto & AIRA classes intact under R8
-keep class com.google.mediapipe.** { *; }
-keep class com.google.protobuf.** { *; }
-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.** { *; }
-keep class org.vosk.** { *; }
-keep class com.k2fsa.sherpa.onnx.** { *; }
-keep class androidx.security.crypto.** { *; }
-keep class com.google.crypto.tink.** { *; }
-keep class com.aira.mobile.** { *; }

# Ignore optional/compile-time-only references inside Tink, MediaPipe, JNA, Commons-Compress & AutoValue
-dontwarn org.apache.commons.compress.**
-dontwarn org.tukaani.xz.**
-dontwarn com.github.luben.zstd.**
-dontwarn org.brotli.**
-dontwarn com.google.api.client.http.**
-dontwarn com.google.mediapipe.framework.image.**
-dontwarn com.google.protobuf.**
-dontwarn com.google.auto.value.**
-dontwarn java.awt.**
-dontwarn com.sun.jna.**
-dontwarn org.checkerframework.**
-dontwarn com.google.errorprone.**
-dontwarn javax.annotation.**
-dontwarn javax.lang.model.**
-dontwarn org.joda.time.**
