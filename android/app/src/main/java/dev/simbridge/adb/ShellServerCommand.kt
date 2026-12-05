package dev.simbridge.adb

/** The `shell:` commands that start dev.simbridge.shell.ShellMain from our own APK, and their results. */
internal object ShellServerCommand {
    /** Process name of the server; `server --replace` only ever kills a process with this name. */
    const val SERVER_NAME = "simbridge-server"

    const val STARTED = "server: started"
    const val ALREADY_RUNNING = "server: already running"

    /** `info` mode: prints device info (with the UID it runs as) and opens no audio capture. */
    fun info(apkPath: String) =
        "CLASSPATH=${quote(apkPath)} app_process / dev.simbridge.shell.ShellMain info --no-ask 2>&1"

    /**
     * Starts the long-running server so that it outlives this adb stream. adbd gives a plain
     * `shell:` service a PTY and hangs it up when the stream closes, so: SIGHUP is ignored, the
     * server gets its own session, and the shell waits (`$(…)` ends at end of file) until the server
     * has printed one line and closed its output by itself.
     *
     * Nothing secret may be added here: adbd's identity is not verified, and every process of the
     * shell UID can read command lines. The token goes over binder (see ServerAttachProvider).
     */
    fun server(apkPath: String, replace: Boolean, whenIdle: Boolean = false) =
        "umask 077; trap '' HUP; echo \"$(CLASSPATH=${quote(apkPath)} setsid app_process / --nice-name=$SERVER_NAME " +
            "dev.simbridge.shell.ShellMain server${if (replace) " --replace" else ""}${if (whenIdle) " --when-idle" else ""} </dev/null 2>&1 &)\""

    /** True when ShellMain reported that it runs as the shell UID (2000). */
    fun ranAsShell(output: String) = output.lineSequence()
        .filter { it.startsWith("device: ") }
        .any { SHELL_UID.containsMatchIn(it) }

    /** Quotes for sh. */
    fun quote(s: String) = "'" + s.replace("'", "'\\''") + "'"

    private val SHELL_UID = Regex("\"uid\":\\s*2000(?![0-9])")
}
