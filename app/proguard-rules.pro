# Native WebRTC JNI entry points and callbacks are looked up by name.
-keep class org.webrtc.** { *; }
-keepattributes Signature,InnerClasses,EnclosingMethod
# Optional Android HPKE API used by Tink's X-Wing implementation on newer SDKs.
-dontwarn android.crypto.hpke.**
# Conscrypt calls this Tink constructor reflectively from the Android runtime.
-keepclassmembers class com.google.crypto.tink.hybrid.internal.HpkeKeyCreator$HpkeRawKeySpec {
    public <init>(byte[]);
    public java.lang.String getFormat();
}
# WebRTC 150 native bootstrap resolves these helpers by their original names.
-keep class org.jni_zero.** { *; }
# Optional custom class-loader bridge is absent from the WebRTC AAR; this app uses its default loader.
-dontwarn org.jni_zero.JniZeroJni
-keep class app.submarine.net.EmbeddedYggdrasil { native <methods>; }
