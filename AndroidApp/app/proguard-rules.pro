# July Assistant R8 / ProGuard rules

# org.json is used directly and through Android's bundled implementation.
-keep class org.json.** { *; }

# Tink AEAD keysets and Android Keystore integration use reflection/JNI.
-keep class com.google.crypto.tink.** { *; }
-dontwarn com.google.crypto.tink.**
-dontwarn javax.annotation.**

# DataStore serializers and Tink-backed serializer wrappers.
-keep class androidx.datastore.** { *; }
-keep class androidx.datastore.tink.** { *; }
-dontwarn androidx.datastore.**

# Moonshine Voice JNI and callback classes.
-keep class ai.moonshine.** { *; }
-keepclasseswithmembernames class ai.moonshine.** { native <methods>; }
-dontwarn ai.moonshine.**

# Sherpa-ONNX offline TTS JNI bridge (Piper VITS runtime).
-keep class com.k2fsa.sherpa.onnx.** { *; }
-keepclasseswithmembernames class com.k2fsa.sherpa.onnx.** { native <methods>; }
-dontwarn com.k2fsa.sherpa.onnx.**

# Keep native method names for any bundled JNI library.
-keepclasseswithmembernames class * { native <methods>; }

# WorkManager / Room reflective no-arg constructors (R8 full mode / AGP 9).
-keep class * extends androidx.room.RoomDatabase { <init>(); }
-keep class * extends androidx.work.InputMerger { <init>(); }
