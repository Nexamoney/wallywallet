# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name to the JavaScript interface
# class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}

# Uncomment this to preserve the line number information for
# debugging stack traces.
# Line numbers stay in stack traces; class and method names are obfuscated (Play requires it).  Play Console deobfuscates crash
# reports with the mapping.txt that AGP puts in the bundle.  For other reports, keep build/outputs/mapping/release/mapping.txt
# for each release and decode them with retrace.
-keepattributes SourceFile,LineNumberTable

# If you keep the line number information, uncomment this to
# hide the original source file name.
#-renamesourcefileattribute SourceFile

# libnexa's native code finds this class by name and throws it with JNI ThrowNew (its single-String constructor).  Renamed, a native error
# would surface as NoClassDefFoundError.  libnexakotlin publishes this rule itself after 0.7.8; until Wally uses that, keep it here.
-keep class org.nexa.libnexakotlin.LibNexaException {
    <init>(java.lang.String);
}

-dontwarn org.slf4j.impl.StaticLoggerBinder
-dontwarn java.sql.JDBCType
# ML Kit (via firebase-components) instantiates its ComponentRegistrars reflectively through their no-arg
# constructor.  firebase-components' consumer rule keeps only the classes, and R8 full mode does not implicitly
# keep the default constructor, so without this ML Kit fails to initialize and QR scanning silently does nothing.
-keep class * implements com.google.firebase.components.ComponentRegistrar { public <init>(); }
