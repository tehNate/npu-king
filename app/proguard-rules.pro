# TFLite is loaded reflectively by the interpreter and delegate registry.
-keep class org.tensorflow.lite.** { *; }
-keepclasseswithmembers class org.tensorflow.lite.** { *; }
-dontwarn org.tensorflow.lite.**
