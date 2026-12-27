# R8 is off (minifyEnabled = false in build.gradle). These rules are here for
# the day it is turned on: the engine's native code finds its Java classes by
# name, and Android finds DroidPod's own components the same way.
-keep class com.cefrium.** { *; }
-keep class me.hyunseob.droidpod.** { *; }
