# JNA discovers native interfaces, structures and callbacks through reflection.
-keep class com.sun.jna.** { *; }
-keep class org.oms.signer.bindings.** { *; }
# The separate release test APK calls these platform secret-boundary helpers.
-keep class org.oms.signer.session.SecretInputKt { *; }
-dontwarn java.awt.**
