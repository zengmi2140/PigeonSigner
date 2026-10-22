# JNA discovers native interfaces, structures and callbacks through reflection.
-keep class com.sun.jna.** { *; }
-keep class org.oms.signer.bindings.** { *; }
# The separate release test APK calls these platform secret-boundary helpers.
-keep class org.oms.signer.session.SecretInputKt { *; }
# Separately compiled instrumentation must use the original null-check call signature.
-keepclassmembers,allowobfuscation class kotlin.jvm.internal.Intrinsics {
    public static void checkNotNullExpressionValue(java.lang.Object, java.lang.String);
}
# UniFFI unsigned arguments also cross the independently compiled test boundary.
-keepclassmembers,allowobfuscation class kotlin.UByte { public static byte constructor-impl(byte); }
-keepclassmembers,allowobfuscation class kotlin.UShort { public static short constructor-impl(short); }
-keepclassmembers,allowobfuscation class kotlin.UInt { public static int constructor-impl(int); }
-keepclassmembers,allowobfuscation class kotlin.ULong { public static long constructor-impl(long); }
-dontwarn java.awt.**
