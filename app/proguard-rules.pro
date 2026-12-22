# TFLite is loaded reflectively by the interpreter and delegate registry.
-keep class org.tensorflow.lite.** { *; }
-keepclasseswithmembers class org.tensorflow.lite.** { *; }
-dontwarn org.tensorflow.lite.**

# Qwen JNI bridge (methods are resolved by exact JNI names).
-keep class com.batchdaddy.llm.QwenEngine { *; }
-keepclasseswithmembernames class * { native <methods>; }
-keep class com.google.mlkit.** { *; }
-dontwarn com.google.mlkit.**
