# UniFFI + JNA keep rules
-keepattributes RuntimeVisibleAnnotations
-keep class com.sun.jna.** { *; }
-keepclassmembers class * extends com.sun.jna.** { public *; }
-keep interface com.sun.jna.** { *; }
-keep class uniffi.drift_core.** { *; }
-keepclassmembers class uniffi.drift_core.** { *; }
-keep class uniffi.** { *; }
-keepclassmembers class uniffi.** { *; }
-dontwarn com.sun.jna.**
-dontwarn java.awt.**
-dontwarn javax.naming.**

# Media3 PlayerControlView settings popup dismissal on biometric lock
-keepclassmembers,allowshrinking class androidx.media3.ui.PlayerControlView {
    android.widget.PopupWindow settingsWindow;
}
