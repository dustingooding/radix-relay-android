# Keep UniFFI generated Kotlin classes
-keep class uniffi.** { *; }

# The bindings load native code through JNA, which relies on reflection
-keep class com.sun.jna.** { *; }
-keepclassmembers class * extends com.sun.jna.** { public *; }
-dontwarn java.awt.**
