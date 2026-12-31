# The app is open source: only remove unused code, so stack traces remain readable
-dontobfuscate

# protobuf accesses the generated classes by reflection
-keep class com.github.ruediste.p2psync.proto.** { *; }
-keep class * extends com.google.protobuf.GeneratedMessage { *; }
-keep class * extends com.google.protobuf.GeneratedMessage$Builder { *; }
-keepclassmembers enum * implements com.google.protobuf.ProtocolMessageEnum { *; }
-dontwarn com.google.protobuf.**

# loaded as a service
-keep class io.github.ruediste.p2psync.platform.LogcatServiceProvider { *; }

# called by the native library, which finds the function by its name
-keepclasseswithmembernames,includedescriptorclasses class * { native <methods>; }
