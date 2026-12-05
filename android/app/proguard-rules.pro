# Nothing is renamed: the shell server is started by class name (app_process), logs stay readable.
-dontobfuscate

# Our own code and the protocol are kept as they are, also what only app_process, JNI or reflection reaches. Only Compose,
# AndroidX and the Kotlin libraries are shrunk.
-keep class dev.simbridge.** { *; }
-keep class com.google.protobuf.** { *; }
-dontwarn com.google.protobuf.**
