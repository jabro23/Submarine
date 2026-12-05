# Native WebRTC JNI entry points and callbacks are looked up by name.
-keep class org.webrtc.** { *; }
-keepattributes Signature,InnerClasses,EnclosingMethod
# Optional Android HPKE API used by Tink's X-Wing implementation on newer SDKs.
# Tink falls back to its own implementation when the platform provider is absent.
-dontwarn android.crypto.hpke.**
# WebRTC 150 native bootstrap resolves these helpers by their original names.
-keep class org.jni_zero.** { *; }
# Optional custom class-loader bridge is absent from the WebRTC AAR; this app uses its default loader.
-dontwarn org.jni_zero.JniZeroJni
