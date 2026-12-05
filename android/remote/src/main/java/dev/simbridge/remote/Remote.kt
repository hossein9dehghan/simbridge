package dev.simbridge.remote

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import dev.simbridge.link.key.KeystoreSeal
import dev.simbridge.link.power.AndroidCpuLock
import dev.simbridge.link.power.WakeHolds
import dev.simbridge.link.store.AtomicTextFile
import dev.simbridge.remote.ble.AndroidCentralPort
import dev.simbridge.remote.ble.BleConnector
import dev.simbridge.remote.ble.QueuedCentral
import dev.simbridge.remote.call.AndroidCalls
import dev.simbridge.remote.link.ConnectionMode
import dev.simbridge.remote.link.LinkClient
import dev.simbridge.remote.link.LinkNote
import dev.simbridge.remote.link.RemoteState
import dev.simbridge.remote.link.ThreadLoop
import dev.simbridge.remote.pairing.KeystoreKeys
import dev.simbridge.remote.pairing.PairingBook
import dev.simbridge.remote.store.AesSeal
import dev.simbridge.remote.store.AndroidSql
import dev.simbridge.remote.store.PhoneDb
import dev.simbridge.remote.store.StoreKey
import dev.simbridge.remote.wifi.NsdBrowser
import dev.simbridge.remote.wifi.SocketOpener
import dev.simbridge.remote.wifi.WifiConnector
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.security.KeyStore
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService

/**
 * The second phone's side of SimBridge, one per process: the connection ([link]) and what is known of the SIM phone that is used ([phone]). The app's entry point.
 * Does nothing until [start], which only the role "second phone" calls.
 */
class Remote private constructor(private val context: Context) {
    private val directory = directory(context)

    /** Android keeps the CPU awake for at most 30 s at a time, around what arrives. */
    private val awake: WakeHolds = WakeHolds(AndroidCpuLock(context), SystemClock::elapsedRealtime)
    private val linkThread: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { Thread(it, "simbridge-remote").apply { isDaemon = true } }
    private val syncThread: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { Thread(it, "simbridge-remote-sync").apply { isDaemon = true } }
    private val diskThread: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "simbridge-remote-disk").apply { isDaemon = true } }
    private val blocking: ExecutorService = Executors.newCachedThreadPool { Thread(it, "simbridge-remote-io").apply { isDaemon = true } }

    private val loop = ThreadLoop(linkThread, SystemClock::uptimeMillis, awake)
    internal val port = AndroidCentralPort(context, RemoteScanReceiver::class.java)
    private val browser = NsdBrowser(context, loop)
    private val book = PairingBook(AtomicTextFile(File(directory, "phones")))
    val history = RemoteHistory(AtomicTextFile(File(directory, "history")), diskThread)

    val link: RemoteLink
    private val phones = MutableStateFlow<RemotePhone?>(null)

    /** The SIM phone that is used; null: none is paired, or its data cannot be opened now. */
    val phone: StateFlow<RemotePhone?> get() = phones

    /** Calls, and their sound. */
    val calls: AndroidCalls

    /** Set by the app before [start]: what later parts add to every phone (calls, files, notifications). On the thread of its engines. */
    var onPhone: (RemotePhone) -> Unit = {}

    private val problems = CoroutineExceptionHandler { _, _ -> } // may quote user data: not logged
    private val scope = CoroutineScope(syncThread.asCoroutineDispatcher() + SupervisorJob() + problems)
    private var started = false
    private var visible = 0

    init {
        val central = QueuedCentral(loop, port) { blocking.execute(it) }
        val ble = BleConnector(loop, central) { note ->
            history.add(
                when (note) {
                    BleConnector.Note.Connected -> LinkNote.Connected
                    is BleConnector.Note.Disconnected -> LinkNote.Disconnected(note.reason)
                    is BleConnector.Note.Power -> LinkNote.Bluetooth(note.on)
                },
            )
        }
        val wifi = WifiConnector(loop, browser, SocketOpener(loop, browser.sockets, NsdBrowser::tune))
        val client = LinkClient(
            loop, ble, wifi, book, KeystoreKeys(directory), awake, sleptMs = { SystemClock.elapsedRealtime() - SystemClock.uptimeMillis() },
        )
        link = RemoteLink(loop, client, awake)
        link.onNote = history::add
        calls = AndroidCalls(context, link, phones)
        link.onCall = calls::incoming
        link.onState = calls::linkChanged
    }

    /** Connects and keeps connecting, until [stop]. */
    @Synchronized
    fun start() {
        if (started) return link.start()
        started = true
        history.add(RemoteEvent.PROCESS_START)
        link.begin()
        link.setMode(mode(context))
        link.start()
        scope.launch { deleteOrphans() }
        scope.launch { link.state.collect { follow(it) } }
        scope.launch {
            link.messages.collect { message ->
                // Right after pairing the phone speaks before it is opened here.
                val mine = withTimeoutOrNull(OPEN_MS) { combine(phones, link.state) { phone, _ -> phone }.first { it?.id == message.phone } }
                mine?.receive(message)
            }
        }
        scope.launch { link.unpaired.collect { (gone, _) -> erase(gone.id) } }
    }

    fun stop() = link.stop()

    /** One of the app's screens is on: what comes is seen there, and needs no notification. */
    val isLooked: Boolean get() = synchronized(this) { visible > 0 }

    /** The app is looked at. */
    fun setForeground(on: Boolean) {
        // One activity starts before the other one stops.
        val looked = synchronized(this) {
            visible = maxOf(0, visible + if (on) 1 else -1)
            visible > 0
        }
        link.setForeground(looked)
        scope.launch { phones.value?.people?.opened() }
    }

    fun setMode(mode: ConnectionMode) {
        prefs(context).edit().putString(MODE, mode.name).apply()
        link.setMode(mode)
    }

    private suspend fun follow(state: RemoteState) {
        val wanted = if (state.pairing) phones.value?.id else state.phone
        if (phones.value?.id != wanted) {
            val old = phones.value
            phones.value = null
            old?.close(erase = false)
            if (wanted != null) phones.value = open(wanted)
        }
        phones.value?.let { if (!state.pairing && it.id == state.phone) it.sessionChanged(state.activeSession) }
    }

    private fun file(id: String) = File(directory, "phone-$id.db")

    /** Null: not now. */
    private fun open(id: String): RemotePhone? = try {
        var key = StoreKey(storeKey, KeystoreSeal(SEAL)).load()
        if (key == null) {
            // New, or Android lost its key: then nothing here can be read again, and the SIM phone has everything.
            directory.listFiles { f -> f.name.startsWith("phone-") }?.forEach { it.delete() }
            key = StoreKey(storeKey, KeystoreSeal(SEAL)).create()
        }
        var db = PhoneDb(AndroidSql(context, file(id)), AesSeal(key))
        if (!db.isReadable()) {
            db.close()
            delete(id)
            db = PhoneDb(AndroidSql(context, file(id)), AesSeal(key))
        }
        val mine = CoroutineScope(syncThread.asCoroutineDispatcher() + SupervisorJob() + problems)
        RemotePhone(id, mine, link, db, awake, pictures = pictures(id), fileFolder = files(id)).also { phone ->
            phone.checkup.onModel = { link.rename(id, it) }
            onPhone(phone)
        }
    } catch (_: Exception) {
        null // Keystore or disk: the next change of the state tries again
    }

    private val storeKey get() = AtomicTextFile(File(directory, "store-key"))

    private suspend fun erase(id: String) {
        val open = phones.value
        if (open?.id == id) {
            phones.value = null
            open.close(erase = true)
        }
        delete(id)
    }

    private fun pictures(id: String) = File(directory, "pictures-$id")
    private fun files(id: String) = File(directory, "files-$id")

    private fun delete(id: String) {
        listOf("", "-wal", "-shm", "-journal").forEach { File(file(id).path + it).delete() }
        pictures(id).deleteRecursively()
        files(id).deleteRecursively()
    }

    /** Of a pairing that was interrupted: keys without a phone. */
    private fun deleteOrphans() {
        val used = book.list().map { it.keyId }.toSet()
        try {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            store.aliases().toList().filter { it.startsWith(KeystoreKeys.PREFIX) && it != KeystoreKeys.SEAL && it != SEAL && it.removePrefix(KeystoreKeys.PREFIX) !in used }.forEach(store::deleteEntry)
            directory.listFiles { f -> f.name.startsWith("key-") && f.name.removePrefix("key-") !in used }?.forEach { it.delete() }
        } catch (_: Exception) {
            // They open nothing.
        }
    }

    companion object {
        private const val SEAL = "simbridge-remote-store-v1"
        private const val MODE = "mode"
        private const val ON = "on"
        private const val DELETE_THERE = "deleteThere"
        private const val OPEN_MS = 60_000L

        @SuppressLint("StaticFieldLeak") // holds the application context only
        private var instance: Remote? = null

        @Synchronized
        fun get(context: Context): Remote = instance ?: Remote(context.applicationContext).also { instance = it }

        internal fun directory(context: Context) = File(context.noBackupFilesDir, "simbridge_remote")

        internal fun prefs(context: Context) = context.getSharedPreferences("simbridge_remote", Context.MODE_PRIVATE)

        fun mode(context: Context): ConnectionMode = prefs(context).getString(MODE, null)?.let { name -> ConnectionMode.entries.firstOrNull { it.name == name } } ?: ConnectionMode.AUTOMATIC

        /** Whether the connection is wanted, also after a restart: from the choice of the role until the user turns it off. */
        fun isOn(context: Context): Boolean = prefs(context).getBoolean(ON, true)

        /** Deleting here may delete on the SIM phone too, where that phone allows it. Off until the user switches it on (privacy). */
        fun deletesThere(context: Context): Boolean = prefs(context).getBoolean(DELETE_THERE, false)

        fun setDeletesThere(context: Context, on: Boolean) = prefs(context).edit().putBoolean(DELETE_THERE, on).apply()

        /** Turns the connection on, also for later starts. Call while the app is looked at. */
        @SuppressLint("ApplySharedPref")
        fun enable(context: Context) {
            prefs(context).edit().putBoolean(ON, true).commit()
            context.startForegroundService(Intent(context, RemoteService::class.java))
        }

        @SuppressLint("ApplySharedPref")
        fun disable(context: Context) {
            prefs(context).edit().putBoolean(ON, false).commit()
            context.stopService(Intent(context, RemoteService::class.java))
            get(context).stop()
        }

        /** Something happened that the connection is for: run, and in the foreground if Android allows it now. */
        internal fun ensureRunning(context: Context) {
            if (!isOn(context)) return
            try {
                context.startForegroundService(Intent(context, RemoteService::class.java))
            } catch (_: RuntimeException) {
                // ForegroundServiceStartNotAllowedException: it runs for as long as Android keeps the process.
            }
            get(context).start()
        }
    }
}
