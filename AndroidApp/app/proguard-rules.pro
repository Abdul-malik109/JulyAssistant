# July Assistant R8 / ProGuard rules

# org.json is used directly and through Android's bundled implementation.
-keep class org.json.** { *; }

# Sherpa-ONNX is an optional, user-supplied AAR loaded via reflection.
-keep class com.k2fsa.sherpa.onnx.** { *; }
-keepclasseswithmembernames class com.k2fsa.sherpa.onnx.** { native <methods>; }
-dontwarn com.k2fsa.sherpa.onnx.**

# Tink AEAD keysets and Android Keystore integration use reflection/JNI.
-keep class com.google.crypto.tink.** { *; }
-dontwarn com.google.crypto.tink.**
-dontwarn javax.annotation.**

# DataStore serializers and Tink-backed serializer wrappers.
-keep class androidx.datastore.** { *; }
-keep class androidx.datastore.tink.** { *; }
-dontwarn androidx.datastore.**

# Keep native method names for any bundled JNI library.
-keepclasseswithmembernames class * { native <methods>; }
