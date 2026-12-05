# protobuf-lite reads generated message fields by name.
-keepclassmembers class * extends com.google.protobuf.GeneratedMessageLite { <fields>; }

# libopus: native methods are found by name.
-keep class dev.simbridge.link.audio.OpusNative { native <methods>; }
