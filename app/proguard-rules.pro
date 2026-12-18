# Keep JNI entry points (called by name from Kotlin).
-keepclasseswithmembernames class * {
    native <methods>;
}