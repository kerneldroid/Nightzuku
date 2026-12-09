-keepclassmembers class * implements android.os.Parcelable {
    public static final ** CREATOR;
}

-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

-assumenosideeffects class kotlin.jvm.internal.Intrinsics {
	public static void check*(...);
	public static void throw*(...);
}

-assumenosideeffects class java.util.Objects{
    ** requireNonNull(...);
}

# Enum.valueOf (used by Java deserialization of Serializable enums, e.g. enums stored
# in saved-state Bundles) reflectively calls values(); keep it like proguard-android-optimize.txt does.
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

-keepnames class moe.shizuku.api.BinderContainer

# InstalledPackagesCompat resolves this service holder by name/field at runtime.
# Without the keep rule R8 renames the class and drops the field, breaking package queries.
-keep class rikka.hidden.compat.Services { *; }

# Missing class android.app.IProcessObserver$Stub
# Missing class android.app.IUidObserver$Stub
-keepclassmembers class rikka.hidden.compat.adapter.ProcessObserverAdapter {
    <methods>;
}

-keepclassmembers class rikka.hidden.compat.adapter.UidObserverAdapter {
    <methods>;
}

# Entrance of Shizuku service
-keep class rikka.shizuku.server.ShizukuService {
    public static void main(java.lang.String[]);
}

# Entrance of user service starter
-keep class moe.shizuku.starter.ServiceStarter {
    public static void main(java.lang.String[]);
}

# Entrance of ArgvTrampoline for oversized app_process commands
-keep class moe.shizuku.starter.ArgvTrampoline {
    public static void main(java.lang.String[]);
}

# Entrance of shell
-keep class moe.shizuku.manager.shell.Shell {
    public static void main(java.lang.String[], java.lang.String, android.os.IBinder, android.os.Handler);
}

# AndroidX Window uses optional platform/OEM extension APIs through reflection.
-dontwarn androidx.window.extensions.**
-dontwarn androidx.window.sidecar.**

-assumenosideeffects class android.util.Log {
    public static *** d(...);
}

-assumenosideeffects class moe.shizuku.manager.utils.Logger {
    public *** d(...);
}

#noinspection ShrinkerUnresolvedReference
-assumenosideeffects class rikka.shizuku.server.util.Logger {
    public *** d(...);
}

-allowaccessmodification
-repackageclasses rikka.shizuku
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# HiddenApiIntrospector resolves HiddenApiBypass reflectively in both manager and server processes.
-keep class org.lsposed.hiddenapibypass.HiddenApiBypass {
    public static boolean setHiddenApiExemptions(java.lang.String[]);
    public static boolean addHiddenApiExemptions(java.lang.String[]);
    public static java.util.List getDeclaredMethods(java.lang.Class);
}

# Keep JNI_OnLoad RegisterNatives targets unconditionally
-keep class rikka.rish.RishHost {
    native <methods>;
}
-keep class rikka.rish.RishTerminal {
    native <methods>;
}
