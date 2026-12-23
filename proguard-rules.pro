# Add project specific ProGuard rules here.
# By default, the flags in this file are appended to flags specified
# in {SDKHOME}/tools/proguard/proguard-android.txt
# You can edit the include path and order by changing the proguardFiles
# directive in build.gradle.kts.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# Add any project specific keep options here:

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name to the JavaScript interface
# class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}

-dontobfuscate
-keepattributes SourceFile,LineNumberTable,Signature,*Annotation*
-keep class org.kde.kdeconnect.** {*;}

# SSHd requires mina, and mina uses reflection so some classes would get deleted
-keep class org.apache.sshd.** {*;}
-dontwarn org.apache.sshd.**

# The android-smsmms library uses class casting and reflection internally.
# R8 optimization breaks PduPersister, causing SMSPlugin.onCreate() to crash.
-keep class com.google.android.mms.** {*;}

# Don't let R8 merge exception classes, or crash reports show the wrong type
-keep,allowshrinking class * extends java.lang.Throwable



# Shizuku clipboard image reader resolves these hidden API compatibility methods by reflection.
-keep class rikka.hidden.compat.ActivityManagerApis {
    public static android.content.IContentProvider getContentProviderExternal(java.lang.String, int, android.os.IBinder, java.lang.String);
    public static void removeContentProviderExternal(java.lang.String, android.os.IBinder);
}
-dontwarn android.app.ActivityManagerNative
-dontwarn android.app.ActivityTaskManager$RootTaskInfo
-dontwarn android.app.ContentProviderHolder
-dontwarn android.app.IActivityManager$ContentProviderHolder
-dontwarn android.app.IActivityManager$Stub
-dontwarn android.app.IActivityManager
-dontwarn android.app.IApplicationThread
-dontwarn android.content.IContentProvider
-dontwarn android.os.ServiceManager
