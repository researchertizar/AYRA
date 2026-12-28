# Keep MediaPipe LiteRT native bindings, Keystore crypto & AIRA classes intact under R8
-keep class com.google.mediapipe.** { *; }
-keep class com.google.protobuf.** { *; }
-keep class androidx.security.crypto.** { *; }
-keep class com.google.crypto.tink.** { *; }
-keep class com.aira.mobile.** { *; }
-dontwarn com.google.auto.value.**
-dontwarn org.checkerframework.**
-dontwarn com.google.errorprone.**
-dontwarn javax.annotation.**
