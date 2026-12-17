# Keep JNI, reflection-invoked interfaces, and MLN Lite bindings intact under R8.
-keepattributes SourceFile,LineNumberTable,*Annotation*,Signature,InnerClasses,EnclosingMethod

# App extension & floating controller interfaces exposed to Lua / Root IPC
-keep interface com.autolua.autolua2.extension.** { *; }
-keep class com.autolua.autolua2.extension.** { *; }
-keep interface com.autolua.autolua2.view.FloatController { *; }
-keep class com.autolua.autolua2.view.FloatController$** { *; }
-keep class com.autolua.autolua2.view.imp.FloatControllerImp { *; }

# MLN Lite engine, bridge, and Glide integration
-keep class com.immomo.** { *; }
-keep class com.autolua.autolua2.mln.** { *; }
-keep class org.luaj.** { *; }
-dontwarn com.immomo.**
-dontwarn com.immomo.luanative.hotreload.**
-dontwarn org.luaj.**

# Generated protobuf lite messages
-keepclassmembers class * extends com.google.protobuf.GeneratedMessageLite {
  <fields>;
}
-keep class com.autolua.autolua2.protobuf.** { *; }
-keep class com.autolua.engine.proto.** { *; }

# Netty optional transports / SSL / logging providers
-keep class io.netty.** { *; }
-dontwarn io.netty.**
-dontwarn org.bouncycastle.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
-dontwarn com.jcraft.**
-dontwarn com.ning.**
-dontwarn com.sun.**
-dontwarn reactor.**
-dontwarn rx.**
-dontwarn org.apache.log4j.**
-dontwarn org.apache.logging.log4j.**
-dontwarn org.slf4j.**
-dontwarn org.eclipse.jetty.**
-dontwarn org.jboss.marshalling.**
-dontwarn com.google.protobuf.**
-dontwarn com.aayushatharva.**
-dontwarn com.oracle.svm.**
-dontwarn net.jpountz.**
-dontwarn com.github.luben.**
