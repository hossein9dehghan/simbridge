package dev.simbridge.shell

import android.media.AudioManager
import android.os.Process
import android.system.Os
import android.system.OsConstants
import dev.simbridge.server.OutputCleanup
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.system.exitProcess

/**
 * The tools of phase 0, in debug builds only: `ShellMain <mode> [seconds]`.
 *
 * modes: capture | inject | blind | all. Results go to /data/local/tmp/simbridge/<timestamp>/ (report.json + WAV files),
 * readable by the shell UID only.
 *
 * Live audio measurements (numbers only, no audio is stored): audio-all | audio-duplex | audio-mix | audio-mic |
 * audio-ear, with --extra and --no-ask (see [CallAudioProbe]). audio-hold: see [SilenceTrial].
 *
 * Internet sharing: share-probe (reads only), share-on --yes, share-off --yes (see [ShareTool]).
 *
 * volume-probe [--yes]: the volume of calls on each device (see [VolumeTool]).
 *
 * renew-probe: what renewing the app's adb pairing would need; reads only (see [RenewTool]).
 *
 * screen-off: turns the display off as in a call of the iPhone (see [ShellScreen]).
 *
 * clean [--delete]: old results; lists them unless --delete is given.
 */
internal object ProbeTools {
    private const val BASE_DIR = "/data/local/tmp/simbridge"
    private val PROBES = setOf("capture", "inject", "blind", "all")

    /** Before the platform is set up. Returns when the mode is another one. */
    fun early(mode: String, args: Array<String>) {
        restrictFiles()
        if (mode == "clean") clean(delete = "--delete" in args)
    }

    /** Returns when the mode is none of ours. */
    fun run(mode: String, args: Array<String>) {
        if (mode == "audio-hold") SilenceTrial.main(args)
        if (mode == "volume-probe") VolumeTool.main(args)
        if (mode == "renew-probe") RenewTool.main()
        if (mode == "screen-off") {
            Log.i(ShellScreen.off())
            exitProcess(0)
        }
        if (mode.startsWith("share-")) ShareTool.main(mode, args)
        if (mode.startsWith("audio-")) CallAudioProbe.main(mode, args, File(BASE_DIR), ShellMain.deviceInfo())
        if (mode in PROBES) probe(mode, args.getOrNull(1)?.toIntOrNull() ?: 5, interactive = "--no-ask" !in args)
    }

    private fun probe(mode: String, seconds: Int, interactive: Boolean): Nothing {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val outDir = File(BASE_DIR, stamp).apply { mkdirs() }
        val report = JSONObject()
            .put("device", ShellMain.deviceInfo())
            .put("mode", mode)

        Log.i("device: ${report.getJSONObject("device")}")
        val inject = InjectProbe(interactive)
        report.put("output_devices", JSONArray(inject.outputDevices()))
        warnIfNotInCall()

        if (mode == "capture" || mode == "all") {
            Log.i("\n=== CAPTURE: ask the remote party to keep talking ===")
            report.put("capture", JSONArray(CaptureProbe(outDir, seconds).run()))
        }
        if (mode == "inject" || mode == "all") {
            Log.i("\n=== INJECT: the remote party listens and tells you what they heard ===")
            report.put("inject", JSONArray(inject.run()))
        }

        if (mode == "blind") {
            inject.blindBlocker()?.let {
                Log.i("\nBLIND TEST NOT STARTED: $it")
                outDir.deleteRecursively()
                exitProcess(3)
            }
            Log.i("\n=== BLIND: the listener counts beeps; 0 means they heard nothing ===")
            val key = inject.runBlind { trial, total ->
                Log.i("\nTRIAL $trial of $total - say \"trial $trial\" to the listener now")
                for (s in 4 downTo 1) { print("$s "); System.out.flush(); Thread.sleep(1_000) }
                Log.i("listen")
            }
            report.put("blind_key", JSONArray(key))
            Log.i("\nDONE. Write the listener's numbers in the chat; the answer key stays sealed until then.")
        }

        File(outDir, "report.json").writeText(report.toString(2))
        Log.i("\nreport: ${outDir.absolutePath}/report.json")
        exitProcess(0)
    }

    /** Apps may read /data/local/tmp as far as the file modes allow, and results hold call audio. */
    private fun restrictFiles() {
        runCatching {
            val st = Os.lstat(BASE_DIR)
            if (OsConstants.S_ISDIR(st.st_mode) && st.st_uid == Process.myUid()) Os.chmod(BASE_DIR, 0x1c0) // 0700
        }
    }

    private fun clean(delete: Boolean): Nothing {
        val base = File(BASE_DIR)
        if (delete) Log.i("deleted: ${OutputCleanup.delete(base)}")
        else OutputCleanup.plan(base).forEach { Log.i("would delete: $it") }
        exitProcess(0)
    }

    private fun warnIfNotInCall() {
        val mode = runCatching { FakeContext.instance.getSystemService(AudioManager::class.java).mode }.getOrNull()
        if (mode != AudioManager.MODE_IN_CALL) {
            Log.i("WARNING: audio mode is $mode, not MODE_IN_CALL(2). Start a SIM call first; results will be meaningless otherwise.")
        }
    }
}

