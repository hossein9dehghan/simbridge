package dev.simbridge.shell

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.AttributionSource
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ProviderInfo
import android.media.AudioManager
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import dev.simbridge.adb.ShellServerCommand
import dev.simbridge.link.audio.PhoneSilence
import dev.simbridge.server.AppId
import dev.simbridge.server.AppPeer
import dev.simbridge.server.AppWake
import dev.simbridge.server.AppWatch
import dev.simbridge.server.Attach
import dev.simbridge.server.AudioEngine
import dev.simbridge.server.Backoff
import dev.simbridge.server.FrameIo
import dev.simbridge.server.Handover
import dev.simbridge.server.HeldLock
import dev.simbridge.server.LinkFd
import dev.simbridge.server.ServerActions
import dev.simbridge.server.ServerCode
import dev.simbridge.server.ServerSession
import dev.simbridge.server.ShareEngine
import dev.simbridge.server.ShareReport
import dev.simbridge.server.SoundLog
import dev.simbridge.server.Wire
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.security.MessageDigest
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * The long-running server, as the shell UID. It listens on nothing. While the app is in the
 * foreground (or runs its foreground service) and no session exists, the server calls the app's
 * ServerAttachProvider, which hands it one end of a socket pair (see [Attach]).
 *
 * Why not a listening abstract socket: SELinux allows no connection between an untrusted app and
 * the shell domain, in either direction. A connected socket passed over binder is allowed, and
 * binder tells both sides who the other is.
 *
 * Writes nothing to disk except an empty-ish lock file (its own PID, mode 600).
 */
@android.annotation.TargetApi(29) // only in the shell server, which ShellMain does not start before Android 10
internal object ServerMain {
    const val EXIT_STOPPED = 0
    const val EXIT_SETUP = 4
    const val EXIT_ALREADY_RUNNING = 5
    const val EXIT_CRASH = 6

    private const val PACKAGE = "dev.simbridge"
    private const val SECURE_SETTINGS = "android.permission.WRITE_SECURE_SETTINGS"
    private const val CALL_CONTROL_OP = "MANAGE_ONGOING_CALLS"
    private const val MESSAGES_OP = "WRITE_SMS"
    private const val LOCK_FILE = "/data/local/tmp/simbridge-server.lock"
    private const val POLL_MS = 3_000L
    private const val GOOD_SESSION_MS = 5_000L
    private const val EAGER_MS = 3_000L
    private const val EAGER_POLL_MS = 300L
    private const val GRANT_TIMEOUT_S = 10L

    private val startedAt = SystemClock.elapsedRealtime()
    private var token: ByteArray? = null
    private var sessions = 0

    /** Once somebody asked for it. */
    private var sharing: ShareEngine? = null
    private var bluetoothSharing: ShareEngine? = null
    private var refusedPeers = 0
    private lateinit var app: App
    private var lock: HeldLock? = null // until the process ends, or a new version takes over

    private class App(val uid: Int, val versionName: String, val versionCode: Long)

    fun run(args: Array<String>): Nothing {
        Thread.setDefaultUncaughtExceptionHandler { _, e ->
            SrvLog.e("crash", e)
            Runtime.getRuntime().halt(EXIT_CRASH)
        }
        if (Process.myUid() != Attach.SHELL_UID) fail("not the shell UID")
        app = currentApp() ?: fail("this code is not the installed $PACKAGE")
        val started = installed() ?: fail("the app cannot be read")
        val takingOver = "--take-over" in args
        if (takingOver) waitForTheOld()
        lock = acquireLock(replace = "--replace" in args, idleOnly = "--when-idle" in args, patient = takingOver) ?: run {
            println(ShellServerCommand.ALREADY_RUNNING)
            SrvLog.i("already running; pid ${Process.myPid()} exits")
            exitProcess(EXIT_ALREADY_RUNNING)
        }
        println("${ShellServerCommand.STARTED} pid=${Process.myPid()} uid=${Process.myUid()}")
        detachStdio()
        ShellSilence.recover()
        ShellControls.recover()
        ShellBluetoothSharing.recover()
        SrvLog.i("started: pid ${Process.myPid()}, uid ${Process.myUid()}, version ${app.versionName}")

        val watch = AppWatch(started)
        val handover = Handover(HandoverWorld)
        val wake = AppWake(takingOver, startedAt)
        val backoff = Backoff(POLL_MS, 60_000)
        var eagerUntil = 0L
        while (true) {
            when (val verdict = watch.look(installed())) {
                AppWatch.Verdict.Same -> Unit
                is AppWatch.Verdict.Stop -> stop(verdict.why)
                // This process runs old code, which works on: without Wi-Fi nobody could start the new one.
                is AppWatch.Verdict.Updated -> {
                    ShellApk.path = verdict.path
                    if (handover.tryTo(verdict.path, secret()) == Handover.Result.LEAVE) stop("the new version took over", followed = true)
                }
            }
            val delay = try {
                val began = SystemClock.elapsedRealtime()
                val active = appIsActive()
                if (wake.look(active, isStopped(), SystemClock.elapsedRealtime())) wakeApp()
                val had = active && attachOnce()
                backoff.reset()
                val now = SystemClock.elapsedRealtime()
                // A call must not wait for the next look: the app expects us back soon (Supervisor.RECONNECT_MS).
                if (had && now - began > GOOD_SESSION_MS) eagerUntil = now + EAGER_MS
                if (now < eagerUntil) EAGER_POLL_MS else POLL_MS
            } catch (e: Exception) {
                val root = rootCause(e)
                SrvLog.e("attach failed: ${root.javaClass.simpleName}: ${root.message}")
                backoff.next()
            }
            SystemClock.sleep(delay)
        }
    }

    // --- A new version of the app

    /** What [ServerSession] needs from the old process, in one line. */
    private fun secret() = token?.joinToString("") { "%02x".format(it) } ?: "-"

    private fun waitForTheOld() {
        val input = System.`in`.bufferedReader()
        val line = input.readLine() ?: fail("nobody to take over from")
        token = if (line == "-") null else ByteArray(line.length / 2) { line.substring(2 * it, 2 * it + 2).toInt(16).toByte() }.also { if (it.size != Wire.TOKEN_BYTES) fail("bad token size") }
        println(Handover.READY)
        System.out.flush()
        if (input.readLine() != Handover.GO) fail("the old server goes on")
    }

    private object HandoverWorld : Handover.World {
        override fun idle() = FakeContext.instance.getSystemService(AudioManager::class.java).mode == AudioManager.MODE_NORMAL &&
            ShellSilence.silencer.state == PhoneSilence.NONE && !ShellSilence.busy && !AudioGuardMain.leftBehind() && !ShellControls.busy &&
            listOf(sharing, bluetoothSharing).none { it?.report()?.state in setOf(ShareReport.State.STARTING, ShareReport.State.STOPPING) }

        override fun spawn(path: String): Handover.Child {
            val builder = ProcessBuilder(
                "/system/bin/setsid", "/system/bin/app_process", "/", "--nice-name=${ShellServerCommand.SERVER_NAME}",
                "dev.simbridge.shell.ShellMain", "server", "--take-over",
            ).redirectError(File("/dev/null"))
            builder.environment()["CLASSPATH"] = path
            return Started(builder.start())
        }

        override fun releaseLock() {
            lock?.release()
            lock = null
        }

        override fun takeLock(): Boolean {
            lock = acquireLock(replace = false, idleOnly = false, patient = true)
            return lock != null
        }

        override fun nowMs() = SystemClock.elapsedRealtime()
        override fun log(text: String) = SrvLog.i(text)
    }

    private class Started(private val process: java.lang.Process) : Handover.Child {
        private val out = process.outputStream.bufferedWriter()
        private val lines = LinkedBlockingQueue<String>()

        init {
            Thread { runCatching { process.inputStream.bufferedReader().forEachLine { if (it.startsWith("server: ")) lines.put(it) } } }.apply { isDaemon = true }.start()
        }

        override fun tell(line: String) {
            out.write("$line\n")
            out.flush()
        }

        override fun hear(timeoutMs: Long): String? = lines.poll(timeoutMs, TimeUnit.MILLISECONDS)
        override fun endsWithin(timeoutMs: Long) = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        override fun kill() {
            process.destroyForcibly()
        }
    }

    /**
     * Device test: a socket made by this process (the shell UID) goes through the same check as the
     * app's, and must be refused. Connects to nothing.
     */
    fun selfTest(): Nothing {
        val app = currentApp() ?: fail("this code is not the installed $PACKAGE")
        val (a, b) = ParcelFileDescriptor.createSocketPair()
        val peer = peerUid(a)
        val refused = runCatching { AppPeer.require(peer, app.uid) }.exceptionOrNull()
        println("self-test: socket made by uid $peer, app uid ${app.uid}: ${refused?.message ?: "ACCEPTED"}")
        a.close()
        b.close()
        exitProcess(if (refused != null) 0 else 1)
    }

    // --- Connecting to the app ---

    /** True after a session, which has ended. */
    private fun attachOnce(): Boolean {
        val socket = askApp() ?: return false
        val link = LinkFd(socket)
        try {
            val peer = peerUid(socket)
            try {
                AppPeer.require(peer, app.uid)
            } catch (e: IOException) {
                refusedPeers++
                throw e
            }
            val current = checkNotNull(token)
            var ready = false
            val end = ServerSession(current, actions).run(FrameIo(link)) {
                ready = true
                sessions++
                SrvLog.i("session $sessions: ready (app uid $peer)")
            }
            SrvLog.i("session ended: $end")
            if (!ready) throw IOException("no handshake") // back off
            return true
        } finally {
            link.release()
        }
    }

    /** SO_PEERCRED: the UID of the process that made this socket pair. */
    @SuppressLint("DiscouragedPrivateApi", "BlockedPrivateApi")
    private fun peerUid(socket: ParcelFileDescriptor): Int {
        val cred = Os::class.java
            .getMethod("getsockoptUcred", FileDescriptor::class.java, Int::class.java, Int::class.java)
            .invoke(null, socket.fileDescriptor, OsConstants.SOL_SOCKET, OsConstants.SO_PEERCRED)!!
        return cred.javaClass.getField("uid").getInt(cred)
    }

    /** Null when the app does not want a connection now. Exits when it wants no server at all. */
    private fun askApp(): ParcelFileDescriptor? {
        val reply = callProvider(
            Bundle().apply { token?.let { putByteArray(Attach.KEY_TOKEN_ID, Attach.tokenId(it)) } },
        )
        when (reply.getString(Attach.KEY_RESULT)) {
            Attach.Result.OK.name -> Unit
            Attach.Result.STOP.name -> stop("the app wants no server")
            else -> return null
        }
        @Suppress("DEPRECATION")
        val socket = reply.getParcelable<ParcelFileDescriptor>(Attach.KEY_SOCKET) ?: throw IOException("no socket")
        reply.getByteArray(Attach.KEY_TOKEN)?.let {
            if (it.size != Wire.TOKEN_BYTES) {
                socket.close()
                throw IOException("bad token size")
            }
            token = it
        }
        if (token == null) {
            socket.close()
            throw IOException("no token")
        }
        return socket
    }

    /**
     * IContentProvider.call through getContentProviderExternal, as the `content` command does it;
     * ContentResolver needs a process that ActivityManager knows.
     */
    @SuppressLint("PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi")
    private fun callProvider(extras: Bundle, method: String = Attach.METHOD): Bundle {
        val am = ActivityManager::class.java.getMethod("getService").invoke(null)!!
        val amClass = Class.forName("android.app.IActivityManager")
        val holderToken = Binder()
        val holder = amClass
            .getMethod("getContentProviderExternal", String::class.java, Int::class.java, IBinder::class.java, String::class.java)
            .invoke(am, Attach.AUTHORITY, 0, holderToken, null)
            ?: throw IOException("the app has no attach provider")
        try {
            val info = holder.javaClass.getField("info").get(holder) as ProviderInfo
            AppPeer.require(info.applicationInfo.uid, app.uid)
            val provider = holder.javaClass.getField("provider").get(holder) ?: throw IOException("provider not ready")
            return callAs(provider, extras, method) ?: throw IOException("empty answer")
        } finally {
            // Otherwise we would keep the app's process important.
            amClass.getMethod("removeContentProviderExternalAsUser", String::class.java, IBinder::class.java, Int::class.java)
                .invoke(am, Attach.AUTHORITY, holderToken, 0)
        }
    }

    /** Who calls is told in another way on Android 10, 11, and from 12 on. */
    @SuppressLint("PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi")
    private fun callAs(provider: Any, extras: Bundle, method: String): Bundle? {
        val text = String::class.java
        val (types, who) = when {
            Build.VERSION.SDK_INT >= 31 -> listOf(AttributionSource::class.java) to listOf(FakeContext.instance.attributionSource)
            Build.VERSION.SDK_INT == 30 -> listOf(text, text) to listOf(Workarounds.PACKAGE_NAME, null)
            else -> listOf(text) to listOf(Workarounds.PACKAGE_NAME)
        }
        return Class.forName("android.content.IContentProvider")
            .getMethod("call", *types.toTypedArray(), text, text, text, Bundle::class.java)
            .invoke(provider, *who.toTypedArray(), Attach.AUTHORITY, method, null, extras) as Bundle?
    }

    /**
     * Only an app that is on screen or runs its foreground service is called. Calling the provider
     * would otherwise start the app, also after the user force-stopped it.
     */
    @SuppressLint("DiscouragedPrivateApi")
    private fun appIsActive(): Boolean {
        val am = FakeContext.instance.getSystemService(ActivityManager::class.java)
        val importance = ActivityManager::class.java.getMethod("getUidImportance", Int::class.java).invoke(am, app.uid) as Int
        return importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE
    }

    private fun isStopped(): Boolean? = runCatching {
        val info = FakeContext.instance.packageManager.getPackageInfo(PACKAGE, 0)
        checkNotNull(info.applicationInfo).flags and ApplicationInfo.FLAG_STOPPED != 0
    }.getOrNull()

    /** With leave to start its foreground service, for a moment. */
    private fun wakeApp() {
        SrvLog.i("the app did not come back after its update: waking it")
        runCatching {
            val p = ProcessBuilder("/system/bin/cmd", "deviceidle", "tempwhitelist", "-d", "20000", PACKAGE).redirectErrorStream(true).redirectOutput(File("/dev/null")).start()
            p.outputStream.close()
            if (!p.waitFor(3, TimeUnit.SECONDS)) p.destroyForcibly()
        }
        callProvider(Bundle(), Attach.WAKE)
    }

    /** The installed app, if it is the one whose code we run. */
    private fun currentApp(): App? = try {
        val info = FakeContext.instance.packageManager.getPackageInfo(PACKAGE, 0)
        val ai = checkNotNull(info.applicationInfo)
        if (ai.sourceDir == System.getProperty("java.class.path")) App(ai.uid, info.versionName.orEmpty(), info.longVersionCode) else null
    } catch (e: PackageManager.NameNotFoundException) {
        null
    }

    /** The installed app, whichever version. */
    private fun installed(): AppId? = try {
        val info = FakeContext.instance.packageManager.getPackageInfo(PACKAGE, PackageManager.GET_SIGNING_CERTIFICATES)
        val ai = checkNotNull(info.applicationInfo)
        val digest = MessageDigest.getInstance("SHA-256")
        val signers = info.signingInfo?.apkContentsSigners.orEmpty().map { s -> digest.digest(s.toByteArray()).joinToString("") { "%02x".format(it) } }
        AppId(ai.uid, ai.sourceDir, signers.toSet())
    } catch (e: PackageManager.NameNotFoundException) {
        null
    }

    // --- Requests ---

    private val actions = object : ServerActions {
        override fun status() = mapOf(
            "uid" to Process.myUid().toString(),
            "pid" to Process.myPid().toString(),
            "uptime_s" to ((SystemClock.elapsedRealtime() - startedAt) / 1000).toString(),
            "sessions" to sessions.toString(),
            "refused_peers" to refusedPeers.toString(),
        )

        override fun version() = mapOf(
            "protocol_min" to Wire.PROTOCOL_MIN.toString(),
            "protocol_max" to Wire.PROTOCOL_MAX.toString(),
            "app_version" to app.versionName,
            "app_version_code" to app.versionCode.toString(),
            "sdk" to Build.VERSION.SDK_INT.toString(),
            "code" to ServerCode.of(System.getProperty("java.class.path").orEmpty()),
        )

        /** Fixed package, fixed permission, no shell: the request carries no parameters at all. */
        override fun grantSecureSettings() {
            run("pm grant", "package", "grant", PACKAGE, SECURE_SETTINGS)
            val granted = FakeContext.instance.packageManager.checkPermission(SECURE_SETTINGS, PACKAGE)
            if (granted != PackageManager.PERMISSION_GRANTED) throw IOException("pm grant had no effect")
            SrvLog.i("granted WRITE_SECURE_SETTINGS to $PACKAGE")
        }

        /** Same rules. The permission is an app-op, so there is nothing to grant with pm. */
        override fun grantCallControl() {
            run("appops set", "appops", "set", "--user", "0", PACKAGE, CALL_CONTROL_OP, "allow")
            if ("allow" !in run("appops get", "appops", "get", "--user", "0", PACKAGE, CALL_CONTROL_OP)) throw IOException("appops set had no effect")
            SrvLog.i("allowed $CALL_CONTROL_OP to $PACKAGE")
        }

        /** Same rules. "default" is how Android has it for every app that is not the messaging app: ignored. */
        override fun allowMessages(on: Boolean): Boolean {
            run("appops set", "appops", "set", "--user", "0", PACKAGE, MESSAGES_OP, if (on) "allow" else "default")
            val now = run("appops get", "appops", "get", "--user", "0", PACKAGE, MESSAGES_OP)
            val allowed = now.lineSequence().any { it.trim().startsWith("$MESSAGES_OP: allow") }
            SrvLog.i("$MESSAGES_OP for $PACKAGE: ${if (allowed) "allowed" else "not allowed"}")
            return allowed
        }

        override val audio = AudioEngine(ShellCallAudio, ShellSilence.silencer, { SoundLog.meter("server") })
            .also { ShellCallAudio.keepReady() }

        override val silence get() = ShellSilence.control

        override fun soundNumbers() = SoundLog.numbers.text()

        override fun screenOff() {
            ShellScreen.off()
        }

        override val renew by lazy { ShellRenew.engine() }

        override val controls by lazy { ShellControls.engine() }

        override val share by lazy { ShellSharing.engine().also { sharing = it } }

        override val bluetoothShare by lazy { ShellBluetoothSharing.engine.also { bluetoothSharing = it } }

        /** [command] consists of constants only. */
        private fun run(name: String, vararg command: String): String {
            val p = ProcessBuilder("/system/bin/cmd", *command).redirectErrorStream(true).start()
            p.outputStream.close()
            if (!p.waitFor(GRANT_TIMEOUT_S, TimeUnit.SECONDS)) {
                p.destroyForcibly()
                throw IOException("$name timed out")
            }
            val buf = ByteArray(512)
            val text = String(buf, 0, p.inputStream.read(buf).coerceAtLeast(0), Charsets.UTF_8).trim()
            if (p.exitValue() != 0) throw IOException("$name: exit ${p.exitValue()} $text")
            return text
        }

        override fun stop(): Unit = stop("the app asked")
    }

    private fun stop(reason: String, followed: Boolean = false): Nothing {
        SrvLog.i("stopping: $reason")
        if (!followed) runCatching { ShellControls.end() }
        if (!followed) runCatching { ShellBluetoothSharing.end() }
        exitProcess(EXIT_STOPPED)
    }

    private fun fail(reason: String): Nothing {
        println("server: not started: $reason")
        SrvLog.e("not started: $reason")
        exitProcess(EXIT_SETUP)
    }

    // --- Process ---

    /** The shell UID's own file, so no app can take the name or the lock. Null: another instance has it. */
    private fun acquireLock(replace: Boolean, idleOnly: Boolean, patient: Boolean): HeldLock? {
        val fd = Os.open(LOCK_FILE, OsConstants.O_RDWR or OsConstants.O_CREAT or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC, 0x180) // 0600
        val st = Os.fstat(fd)
        if (!OsConstants.S_ISREG(st.st_mode) || st.st_uid != Process.myUid()) fail("bad lock file")
        Os.fchmod(fd, 0x180)
        val held = HeldLock.take(FileOutputStream(fd).channel, { Os.close(fd) }) { channel ->
            channel.tryLock() ?: when {
                replace && !(idleOnly && !HandoverWorld.idle()) -> {
                    killOther()
                    wait(channel)
                }
                patient -> wait(channel)
                else -> null
            }
        }
        held?.write(Process.myPid().toString())
        return held
    }

    private fun wait(channel: FileChannel): FileLock? {
        for (i in 1..20) {
            SystemClock.sleep(100)
            channel.tryLock()?.let { return it }
        }
        return null
    }

    /** Kills the process named in the lock file, only if it really is our server. */
    private fun killOther() {
        val pid = runCatching { File(LOCK_FILE).readText().trim().toInt() }.getOrNull() ?: return
        val name = runCatching { File("/proc/$pid/cmdline").readText().substringBefore('\u0000') }.getOrNull()
        val uid = runCatching { Os.stat("/proc/$pid").st_uid }.getOrNull()
        if (pid <= 1 || pid == Process.myPid() || name != ShellServerCommand.SERVER_NAME || uid != Process.myUid()) return
        SrvLog.i("replacing the server with pid $pid")
        runCatching { Os.kill(pid, OsConstants.SIGKILL) }
    }

    private fun detachStdio() {
        System.out.flush()
        val nul = Os.open("/dev/null", OsConstants.O_RDWR, 0)
        for (fd in 0..2) Os.dup2(nul, fd)
        Os.close(nul)
    }
}

/** Logcat tag "SimBridge.srv". Never tokens or payloads. */
private object SrvLog {
    private const val TAG = "SimBridge.srv"
    fun i(msg: String) {
        android.util.Log.i(TAG, msg)
    }

    fun e(msg: String, t: Throwable? = null) {
        android.util.Log.e(TAG, msg, t)
    }
}
