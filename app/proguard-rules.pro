# Keep nothing special; app uses no reflection-based libraries.

# Native JNI class from libLsSec: names must survive R8.
-keep class com.nikon.LsSec.jniLsSec { *; }
