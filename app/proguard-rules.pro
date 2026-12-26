# JNI (airplay_jni.c) resolves the Listener interface methods by name and signature
# and the native methods by mangled name. Keep the whole bridge package unrenamed.
-keep class com.tzuta.stickcast.nativebridge.** { *; }
-keepclassmembers class com.tzuta.stickcast.nativebridge.AirPlayNative$Listener { *; }
# Implementations of Listener must keep the method names JNI looks up.
-keepclassmembers class * implements com.tzuta.stickcast.nativebridge.AirPlayNative$Listener { public *; }
-keepclasseswithmembernames class * { native <methods>; }
