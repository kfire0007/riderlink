# RiderLink ProGuard / R8 rules
-keep class com.riderlink.intercom.protocol.** { *; }
-keep class com.riderlink.intercom.audio.NativeOpus { *; }
-keep class ai.onnxruntime.** { *; }
-keep class com.journeyapps.barcodescanner.** { *; }
-keep class com.google.zxing.** { *; }
-dontwarn com.google.zxing.**
