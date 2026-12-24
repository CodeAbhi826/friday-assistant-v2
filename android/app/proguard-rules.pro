# Preserve JNI methods
-keepclasseswithmembernames class * {
    native <methods>;
}

# Preserve Gson serializable model classes
-keepclassmembers class com.friday.assistant.model.** { *; }
-keep class com.friday.assistant.model.** { *; }

# Preserve ONNX Runtime
-keep class ai.onnxruntime.** { *; }
