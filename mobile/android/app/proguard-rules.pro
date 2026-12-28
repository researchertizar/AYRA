# Keep MediaPipe LiteRT native bindings, Keystore crypto & AIRA classes intact under R8
-keep class com.google.mediapipe.** { *; }
-keep class com.google.protobuf.** { *; }
-keep class androidx.security.crypto.** { *; }
-keep class com.google.crypto.tink.** { *; }
-keep class com.aira.mobile.** { *; }

# Ignore optional/compile-time-only references inside Tink, MediaPipe & AutoValue
-dontwarn com.google.api.client.http.**
-dontwarn com.google.mediapipe.framework.image.**
-dontwarn com.google.protobuf.**
-dontwarn com.google.auto.value.**
-dontwarn org.checkerframework.**
-dontwarn com.google.errorprone.**
-dontwarn javax.annotation.**
-dontwarn javax.lang.model.**
-dontwarn org.joda.time.**
