package app.zerodb.player

import android.app.Application
import android.os.PowerManager
import android.util.Log
import androidx.compose.runtime.*
import androidx.room.Room
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class ZeroApplication : Application() {
    val music by lazy { OnlineMusic(this) }
    internal val deviceLibrary by lazy { DeviceLibraryStore(this) }
    internal val artwork by lazy { TrackArtwork(this) }
    val storage by lazy { MusicStorage(this) }
    val audio by lazy { AudioControl(this) }
    internal val listenBrainz by lazy { ListenBrainz(this) }
    val api by lazy { Supabase() }
    val account by lazy { AccountRepository(api, AccountVault(this, "refresh"), AccountVault(this, "pkce"),
        AccountVault(this, "offline_owner")) }
    val collection: CollectionSync by lazy {
        CollectionSync(Room.databaseBuilder(this, CollectionDatabase::class.java, "collection.db").build(),
            account, api, onAccepted = { devices.announceChange(it) }, onSnapshot = { user, rows -> wave.adopt(user, rows) })
    }
    internal val devices: DeviceLink by lazy {
        DeviceLink(account, api, CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
            log = { Log.i("ZeroDBDevices", it) }, onOpen = { collection.setChannelOpen(it) },
            onChanged = { collection.request() }, keepAwake = ::keepAwake) { describeThisDevice(this) }
    }

    internal val wave by lazy { Wave(this) }
    internal val mixes by lazy { Mixes(this) }

    private val pausedLock by lazy {
        getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "zerodb:paused")
            .apply { setReferenceCounted(false) }
    }

    /** In sleep the heartbeat of the device channel stops, and the server drops this phone within a minute. */
    private fun keepAwake(awake: Boolean) {
        if (awake) pausedLock.acquire(PAUSED_HOLD.inWholeMilliseconds) else if (pausedLock.isHeld) pausedLock.release()
    }

    fun setScreenVisible(visible: Boolean) {
        devices.setScreenVisible(visible)
        if (visible) collection.request(now = true) else collection.sendBeforeSleep { SendChangesJob.schedule(this) }
    }

    /** For a process that may have been started without a screen. False: it is worth trying again later. */
    internal suspend fun sendChanges(): Boolean {
        if (collection.owner == null) {
            val user = try {
                withContext(Dispatchers.IO) { account.localAccount()?.userId ?: account.restore()?.userId }
            } catch (_: SessionExpired) {
                null
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return false
            }
            if (collection.owner == null) collection.attach(user ?: return true)
        }
        devices.setSending(true)
        try {
            if (!collection.sendPending()) return false
            withTimeoutOrNull(ANNOUNCE_TIMEOUT) { devices.awaitAnnounced() }
            return true
        } finally {
            devices.setSending(false)
        }
    }

    override fun onCreate() {
        super.onCreate()
        // Their Compose state must exist before the first screen: created by the playback service while a screen is
        // being composed, it crashes that composition.
        artwork
        devices
        wave
        mixes
    }
}

val LocalCollection = staticCompositionLocalOf<CollectionSync> { error("Missing collection") }

private const val PLAYLIST_ITEM_UNDO_MILLIS = 8_000L
/** Edits made in a row go together. */
private const val SEND_DELAY_MILLIS = 2_000L
private const val ANNOUNCE_TIMEOUT = 10_000L

class CollectionSync(private val db: CollectionDatabase, private val account: AccountRepository,
                     private val api: Supabase, private val onAccepted: (user: String) -> Unit = {},
                     private val onSnapshot: (user: String, CollectionSnapshot) -> Unit = { _, _ -> }) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val lock = Mutex()
    private var jobs: Job? = null
    private var loop: SyncLoop? = null
    private var channelOpen = false
    @Volatile private var generation = 0
    private var sendLater: Job? = null
    private val edits = Dispatchers.IO.limitedParallelism(1)
    private val playlistRemovalTimers = mutableMapOf<String, Job>()
    private var playlistRemovals by mutableStateOf(PlaylistItemRemovals())
    internal val pendingPlaylistItemRemovals get() = playlistRemovals.pending
    internal val hiddenPlaylistItemRemovalIds get() = playlistRemovals.hiddenIds
    private val local = MutableStateFlow<TrackIndex?>(null)
    fun deviceIndex() = local.value

    fun setLibrary(library: Library?) {
        local.value = library?.index
    }
    var owner by mutableStateOf<String?>(null)
        private set
    var snapshot by mutableStateOf(CollectionSnapshot(emptyList()))
        private set
    internal var recentPlaylistIds by mutableStateOf(emptyList<String>())
        private set
    var running by mutableStateOf(false)
        private set
    var status by mutableIntStateOf(0)
        private set
    /** When the last successful exchange since the start of the app began: older changes of other devices are here. */
    internal var syncedFrom = 0L
        private set
    val failed get() = status == R.string.sync_error || status == R.string.sync_setup

    fun attach(user: String?) {
        if (user == owner) return
        jobs?.cancel()
        loop = null
        sendLater?.cancel()
        playlistRemovalTimers.values.forEach { it.cancel() }
        playlistRemovalTimers.clear()
        playlistRemovals = PlaylistItemRemovals()
        generation++
        owner = user
        local.value = null
        snapshot = CollectionSnapshot(emptyList())
        recentPlaylistIds = emptyList()
        status = 0
        syncedFrom = 0
        running = false
        if (user == null) return
        val exchanges = SyncLoop { sync() }.also { it.channelOpen = channelOpen }
        loop = exchanges
        jobs = scope.launch {
            launch {
                db.rows().observe(user).distinctUntilChanged()
                    .combine(local) { rows, index -> CollectionSnapshot(rows, index) }
                    .flowOn(Dispatchers.Default)
                    .collect {
                        snapshot = it
                        playlistRemovals = playlistRemovals.observe(it)
                        onSnapshot(user, it)
                    }
            }
            exchanges.run()
        }
    }

    internal fun markPlaylistOpened(uid: String) {
        recentPlaylistIds = (listOf(uid) + recentPlaylistIds.filterNot { it == uid }).take(12)
    }

    /** Another device has changed something, or the user asks: then [now], without the pause after a failure. */
    fun request(now: Boolean = false) {
        loop?.request(now)
    }

    /** Signals sent while the channel was closed are lost, so opening it is a reason to fetch. */
    internal fun setChannelOpen(open: Boolean) {
        channelOpen = open
        loop?.channelOpen = open
        if (open) request(now = true)
    }

    /** The process may be frozen soon: sends at once, and [guard] has to see to it if that does not work out. */
    internal fun sendBeforeSleep(guard: () -> Unit) {
        val user = owner ?: return
        scope.launch {
            val unsent = hasUnsent(user)
            if (unsent || playlistRemovalTimers.isNotEmpty()) guard()
            if (unsent) request(now = true)
        }
    }

    /** Waits for removals that can still be undone, then sends. False if that has failed. */
    internal suspend fun sendPending(): Boolean {
        playlistRemovalTimers.values.toList().joinAll()
        val user = owner ?: return true
        if (!hasUnsent(user)) return true
        return loop?.exchangeNow() ?: true
    }

    // Edits are written one after another, so the answer includes those already made.
    private suspend fun hasUnsent(user: String) = withContext(edits) { db.rows().pending(user).isNotEmpty() }

    /** [done] tells whether the change is saved on the phone. */
    fun edit(done: (Boolean) -> Unit = {}, block: CollectionEdits.() -> Unit) {
        val user = owner ?: return
        val id = generation
        scope.launch { done(applyEdit(user, id, block)) }
    }

    internal fun stagePlaylistItemRemoval(row: SyncRow) {
        val user = owner ?: return
        val playlistUid = row.text("playlist")
        if (row.owner != user || row.kind != "playlist_item" || row.uid in hiddenPlaylistItemRemovalIds ||
            !snapshot.containsPlaylistItem(row)) return

        playlistRemovals = playlistRemovals.stage(row)
        playlistRemovalTimers.remove(playlistUid)?.cancel()
        val id = generation
        playlistRemovalTimers[playlistUid] = scope.launch {
            delay(PLAYLIST_ITEM_UNDO_MILLIS)
            playlistRemovalTimers.remove(playlistUid)
            val rows = playlistRemovals.forPlaylist(playlistUid)
            if (rows.isEmpty()) return@launch
            playlistRemovals = playlistRemovals.beginCommit(rows)
            val saved = applyEdit(user, id) { rows.values.forEach(::remove) }
            if (id == generation) {
                playlistRemovals = if (saved) playlistRemovals.observe(snapshot)
                    else playlistRemovals.onWriteFailed(rows.keys)
            }
        }
    }

    internal fun undoPlaylistItemRemovals(playlistUid: String) {
        playlistRemovalTimers.remove(playlistUid)?.cancel()
        playlistRemovals = playlistRemovals.undo(playlistUid)
    }

    private suspend fun applyEdit(user: String, id: Int, block: CollectionEdits.() -> Unit): Boolean {
        return try {
            withContext(edits) {
                db.runInTransaction { CollectionEdits(db.rows(), user, local = local.value).block() }
            }
            if (id == generation) {
                status = R.string.sync_pending
                if (sendLater?.isActive != true) sendLater = scope.launch {
                    delay(SEND_DELAY_MILLIS)
                    request()
                }
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (id == generation) status = R.string.edit_error
            false
        }
    }

    private fun cycle(user: String, id: Int): Int {
        val session = account.restore() ?: throw SessionExpired()
        check(session.userId == user)
        val dao = db.rows()
        db.runInTransaction {
            if (dao.point(user, "active") != 1L) {
                dao.clearActive()
                dao.resetPoints(user)
                dao.put(SyncPoint(user, "active", 1))
            }
            // Earlier versions passed over the rows of the wave and the mixes: fetch everything once more.
            if (dao.point(user, "shared") != 1L) {
                dao.put(SyncPoint(user, "cursor", 0))
                dao.put(SyncPoint(user, "shared", 1))
            }
        }
        val reader = SyncReader(db, api)
        reader.pull(session)
        if (id != generation) return 0
        db.runInTransaction { CollectionEdits(dao, user, local = local.value).deduplicateFavorites() }
        val outdated = if (dao.pending(user).isNotEmpty()) {
            var accepted = false
            val old = try {
                SyncWriter(db, api) { accepted = true }.push(session) { id == generation }
            } finally {
                if (accepted) onAccepted(user)
            }
            if (id == generation) reader.pull(session)
            old
        } else false
        return when {
            outdated -> R.string.sync_old
            dao.pending(user).isNotEmpty() -> R.string.sync_pending
            else -> R.string.synced
        }
    }

    /** False if it is worth repeating soon. */
    private suspend fun sync(): Boolean {
        val user = owner ?: return true
        val id = generation
        lock.withLock {
            if (id != generation) return true
            running = true
            val started = System.currentTimeMillis()
            try {
                val result = withContext(Dispatchers.IO) {
                    try {
                        cycle(user, id)
                    } catch (e: HttpFailure) {
                        if (e.status != 401 || id != generation) throw e
                        account.invalidate(user)
                        cycle(user, id)
                    }
                }
                if (id == generation) {
                    status = result
                    syncedFrom = started
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (id == generation) status = when {
                    e is SessionExpired -> R.string.session_expired
                    e is HttpFailure && e.code in setOf("PGRST202", "PGRST205", "42P01", "42883") ->
                        R.string.sync_setup
                    else -> R.string.sync_error
                }
            } finally {
                if (id == generation) running = false
            }
        }
        return status != R.string.sync_error
    }
}
