# Full R8 mode rules for TailRemote native JNI & Kotlinx Serialization

# Keep JNI entry points & callbacks invoked from C11 TailRTC
-keep class com.tailremote.android.rtc.TailRtcHostNative { *; }
-keep class com.tailremote.android.rtc.TailRtcClientNative { *; }
-keep interface com.tailremote.android.rtc.TailRtcHostCallback { *; }
-keep interface com.tailremote.android.rtc.TailRtcClientCallback { *; }
-keep class * implements com.tailremote.android.rtc.TailRtcHostCallback { *; }
-keep class * implements com.tailremote.android.rtc.TailRtcClientCallback { *; }

# Keep kotlinx.serialization generated serializers
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.tailremote.android.data.**$$serializer { *; }
-keepclassmembers class com.tailremote.android.data.** {
    *** Companion;
}
-keepclasseswithmembers class com.tailremote.android.data.** {
    kotlinx.serialization.KSerializer serializer(...);
}
