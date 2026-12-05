package dev.simbridge.server

import java.security.MessageDigest

/** The installed app as the server finds it. [signers]: digests of its certificates. */
internal data class AppId(val uid: Int, val path: String, val signers: Set<String>)

/**
 * Whether the server may go on when the app was updated: only for the same app, which means the same UID (it was never removed in between)
 * and the same certificates. No Android classes.
 */
internal class AppWatch(private val started: AppId) {
    sealed interface Verdict {
        data object Same : Verdict

        /** The same app in another version; this process runs the old one. */
        class Updated(val path: String) : Verdict
        class Stop(val why: String) : Verdict
    }

    private var missing = 0

    /** Null: it is not installed, perhaps only for the moment in which Android replaces it. */
    fun look(now: AppId?): Verdict {
        if (now == null) return if (++missing >= MISSING) Verdict.Stop("the app was removed") else Verdict.Same
        missing = 0
        return when {
            now.uid != started.uid -> Verdict.Stop("another installation of the app")
            started.signers.isEmpty() || now.signers != started.signers -> Verdict.Stop("the app is signed by somebody else")
            now.path != started.path -> Verdict.Updated(now.path)
            else -> Verdict.Same
        }
    }

    companion object {
        /** Looks in a row, [dev.simbridge.shell.ServerMain] makes one every 3 s. */
        const val MISSING = 3
    }
}

/**
 * Android may keep the news of an update from the app (seen on 2026-11-25: skipped while the update stopped the old one), which then stays away until it is opened. The server
 * that took over from the old version's knows that the app ran before, so it wakes it, once; never after the user stopped it. No Android classes.
 */
internal class AppWake(tookOver: Boolean, private val startedMs: Long) {
    private var over = !tookOver

    /** True: now. [stopped]: as the user's force-stop leaves it, or null where that is not known. */
    fun look(active: Boolean, stopped: Boolean?, nowMs: Long): Boolean {
        if (over) return false
        if (active || stopped != false || nowMs - startedMs >= GIVE_UP_MS) {
            over = true
            return false
        }
        if (nowMs - startedMs < PATIENCE_MS) return false
        over = true
        return true
    }

    companion object {
        const val PATIENCE_MS = 12_000L
        const val GIVE_UP_MS = 120_000L
    }
}

/** Names the code that a server runs, without its path. */
internal object ServerCode {
    fun of(apkPath: String): String = MessageDigest.getInstance("SHA-256").digest(apkPath.toByteArray()).take(8).joinToString("") { "%02x".format(it) }
}

/**
 * A server whose app was updated starts the new version itself and leaves when that one works. It needs no adb and no Wi-Fi: the new process
 * is the shell UID because this one is, and [AppWatch] has checked whose code it is. If anything goes wrong, this one goes on. No Android classes.
 */
internal class Handover(private val world: World) {
    interface World {
        /** No call, and nothing of this phone is changed. */
        fun idle(): Boolean
        fun spawn(path: String): Child
        fun releaseLock()

        /** False: somebody else has it. */
        fun takeLock(): Boolean
        fun nowMs(): Long
        fun log(text: String)
    }

    /** The new process. Methods that wait return null or false when the time is over or it ended. */
    interface Child {
        fun tell(line: String)
        fun hear(timeoutMs: Long): String?

        /** It ended within this time. */
        fun endsWithin(timeoutMs: Long): Boolean
        fun kill()
    }

    enum class Result {
        /** Not now, or it did not work: go on. */
        STAY,

        /** The new one runs, or another one does. */
        LEAVE,
    }

    private val tries = HashMap<String, Int>()
    private var nextMs = 0L

    /** [secret]: what the new one needs to be known to the app; it goes through a pipe, never on a command line. */
    fun tryTo(path: String, secret: String): Result {
        if (world.nowMs() < nextMs || (tries[path] ?: 0) >= TRIES || !world.idle()) return Result.STAY
        tries[path] = (tries[path] ?: 0) + 1
        nextMs = world.nowMs() + GAP_MS
        val child = try {
            world.spawn(path)
        } catch (_: Exception) {
            world.log("the new version cannot be started")
            return Result.STAY
        }
        return try {
            run(child, secret)
        } catch (_: Exception) {
            world.log("the new version did not answer")
            child.kill()
            Result.STAY
        }
    }

    private fun run(child: Child, secret: String): Result {
        child.tell(secret)
        if (child.hear(READY_MS) != READY || !world.idle()) {
            world.log("the new version is not ready")
            child.kill()
            return Result.STAY
        }
        world.releaseLock()
        val started = try {
            child.tell(GO)
            child.hear(STARTED_MS)?.startsWith(STARTED) == true
        } catch (_: Exception) {
            false
        }
        // It may still fail, and then nobody would be there.
        if (started && !child.endsWithin(WATCH_MS)) {
            world.log("the new version goes on")
            return Result.LEAVE
        }
        child.kill()
        val mine = world.takeLock()
        world.log(if (mine) "the new version failed, this one goes on" else "another server took over")
        return if (mine) Result.STAY else Result.LEAVE
    }

    companion object {
        const val READY = "server: ready to take over"
        const val STARTED = "server: started"
        const val GO = "go"
        const val TRIES = 3
        const val GAP_MS = 60_000L
        const val READY_MS = 20_000L
        const val STARTED_MS = 5_000L
        const val WATCH_MS = 30_000L
    }
}
