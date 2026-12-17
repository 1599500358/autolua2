# Consumer ProGuard rules for :engine (JNI, root IPC proxies, Parcelables, and reflection).
-keepclasseswithmembernames class * {
  native <methods>;
}

-keep class com.autolua.engine.core.** { *; }
-keep interface com.autolua.engine.core.** { *; }
-keep class com.autolua.engine.base.** { *; }
-keep interface com.autolua.engine.base.** { *; }
-keep class com.autolua.engine.common.** { *; }
-keep interface com.autolua.engine.common.** { *; }
-keep class com.autolua.engine.extension.** { *; }
-keep interface com.autolua.engine.extension.** { *; }
-keep class com.autolua.engine.conceal.** { *; }

# Keep compile-time Android framework hidden-API stubs un-obfuscated (shadowed by bootclasspath at runtime).
-keep class android.os.ServiceManager { *; }
-keep class android.view.SurfaceControl { *; }
-keep class android.app.ActivityThread { *; }
-keep interface android.app.IServiceConnection { *; }

-keepclassmembers class * implements android.os.Parcelable {
  public static final ** CREATOR;
}
-keepclassmembers enum com.autolua.engine.** {
  public static **[] values();
  public static ** valueOf(java.lang.String);
}
-keep class kotlin.Metadata { *; }
