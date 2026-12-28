# Add project specific ProGuard rules here.
-keep class * implements androidx.glance.appwidget.action.ActionCallback { public <init>(); }

# Tilawa v6 offline Quran engine (QuickJS + ONNX Runtime Android)
-keep class dev.tilawa.QuickJs {
    native <methods>;
    private java.lang.Object host(java.lang.String, java.lang.String, java.nio.ByteBuffer[]);
}
-keep class ai.onnxruntime.** { *; }
-dontwarn ai.onnxruntime.**

