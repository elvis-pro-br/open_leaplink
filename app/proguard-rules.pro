# ProGuard rules for LeapLink (ported from OpenAutoLink)
# Keep kotlinx.serialization
# Covers all @Serializable classes including ControlMessage, etc.
# @SerialName values are baked into generated serializer code — no reflection needed.
-keepattributes *Annotation*, InnerClasses
# Linhas na pilha: o log do fim da sessão CarPlay (e qualquer pilha) fica
# traduzível com o mapping.txt do build.
-keepattributes SourceFile, LineNumberTable
-renamesourcefileattribute SourceFile
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.leaplink.app.**$$serializer { *; }
-keepclassmembers class com.leaplink.app.** {
    *** Companion;
}
-keepclasseswithmembers class com.leaplink.app.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Protobuf-lite — keep generated message classes from being stripped
-keep class com.leaplink.app.proto.** { *; }
-keep class * extends com.google.protobuf.GeneratedMessageLite { *; }

# JNI — native code accesses these classes by field/method name via GetFieldID/GetMethodID.
# R8 must not rename or strip them.
-keep class com.leaplink.app.transport.aasdk.AasdkSdrConfig { *; }
-keep class com.leaplink.app.transport.aasdk.AasdkTransportPipe { *; }
-keep class com.leaplink.app.transport.aasdk.AasdkSessionCallback { *; }
-keep class * implements com.leaplink.app.transport.aasdk.AasdkSessionCallback { *; }
-keep class com.leaplink.app.transport.aasdk.AasdkNative { *; }

# DiagnosticLog — native code calls nativeLog() via FindClass + CallStaticVoidMethod
-keep class com.leaplink.app.diagnostics.DiagnosticLog { *; }

# Conscrypt SSL provider — suppress warnings for optional platform classes
-dontwarn com.android.org.conscrypt.SSLParametersImpl
-dontwarn org.apache.harmony.xnet.provider.jsse.SSLParametersImpl

# failureClass na telemetria do CarPlay precisa do nome real da excecao,
# nao do nome ofuscado pelo R8 (achado do teste de campo 10/10).
-keepnames class com.leaplink.app.transport.usb.carplay.** extends java.lang.Throwable
# JNI names are shared with app/src/main/cpp/speex_echo_jni.c.
-keep class com.leaplink.app.audio.SpeexEchoCanceller { native <methods>; }
# Hotspot local do CarPlay sem fio: liblocal_hotspot_radio procura este nome exato.
-keep class com.leaplink.app.transport.usb.carplay.wireless.LegacyHotspotNative { native <methods>; }
