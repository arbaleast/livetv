# Add project-specific ProGuard rules here if needed.
-keep class com.k2fsa.sherpa.onnx.** { *; }
-dontwarn com.k2fsa.sherpa.onnx.**

# CCTV 分片解密 JNI 桥接：native 层按类名与方法名反向查找，禁止混淆与裁剪。
-keep class com.livetv.android.media.CctvNativeDecryptor { *; }

-assumenosideeffects class android.util.Log {
    public static boolean isLoggable(java.lang.String, int);
    public static int v(...);
    public static int d(...);
}
