package com.lemon7679.note.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.File
import java.time.Instant
import kotlin.coroutines.coroutineContext

/** Persistent sync state of one account (files/Note/Sync/<id>.json). */
@Serializable
data class SyncState(
    val version: Int = 2,
    val records: Map<String, SyncRecord> = emptyMap(),
    val conflicts: Map<String, SyncConflict> = emptyMap(),
    val resolutions: Map<String, ConflictResolution> = emptyMap(),
    @Serializable(with = Iso8601Serializer::class) val lastSync: Instant? = null,
    /** The NAS folder as this device last saw it (null: never looked at all of it). */
    val remote: Map<String, RemoteStamp>? = null,
    @Serializable(with = Iso8601Serializer::class) val lastFullScan: Instant? = null,
    /** Names this device's journal in the change feed. */
    val deviceId: String = newId().lowercase(),
    /** This device's journal, and whether the NAS copy is behind it. */
    val journal: ChangeJournal? = null,
    val journalDirty: Boolean = false,
    /** The feed folder exists on the NAS and holds this device's journal. */
    val feedReady: Boolean = false,
    /** How far the other devices' journals have been read (by file name). */
    val feedSeen: Map<String, FeedCursor> = emptyMap(),
)

data class SyncProgress(val phase: Phase, val completed: Int, val total: Int, val currentItem: String?) {
    enum class Phase { SCANNING, TRANSFERRING, FINISHED }

    val fraction: Float get() = if (total == 0) 0f else completed.toFloat() / total
}

data class SyncReport(
    var uploaded: Int = 0,
    var downloaded: Int = 0,
    var deletedLocal: Int = 0,
    var deletedRemote: Int = 0,
    var conflicts: List<SyncConflict> = emptyList(),
    val errors: MutableList<String> = ArrayList(),
    /** Local paths that changed (for refreshing open views). */
    val changedLocalPaths: MutableList<String> = ArrayList(),
    var finished: Instant = Instant.now(),
    /** The pass listed the whole NAS folder (false: it only followed the change feed). */
    var fullScan: Boolean = false,
) {
    val transferred: Int get() = uploaded + downloaded + deletedLocal + deletedRemote
}

sealed class SyncException(message: String) : java.io.IOException(message) {
    class RemoteFolderMissing(path: String) : SyncException("NAS에서 노트 폴더($path)를 찾을 수 없습니다.")
    class SuspiciousEmptyRemote :
        SyncException("NAS 폴더가 비어 있는 것으로 보여 안전을 위해 동기화를 멈췄습니다. NAS 상태를 확인해 주세요.")
}

/** The snapshot a quick pass relied on does not match the NAS; look at all of it. */
private class SnapshotStale : Exception()

/** The change feed is missing, damaged or no longer reaches back far enough. */
private class FeedUnusable : Exception()

/**
 * Two-way mirror between a local folder and a NAS folder.
 *
 * The app always works on the local mirror (fast, offline-capable); the engine
 * reconciles it with the NAS using `SyncPlanner`. State is saved after every
 * ten transfers, so an interrupted sync resumes where it stopped.
 * Entry points that change something are serialized (one at a time per account); reading
 * the state (placeholders, conflicts) never waits for a running sync.
 *
 * A pass is FULL (lists the whole NAS folder) or QUICK (follows the change feed, see
 * `ChangeJournal`). Either way the planner gets the same three inputs; a quick pass takes the
 * NAS side from the snapshot of the last look, brought up to date with the paths other
 * devices journaled. Before a quick pass overwrites or deletes something on the NAS it
 * checks that the snapshot was right about it, and switches to a full pass when it was not.
 */
class SyncEngine(
    private val remote: RemoteFileSystem,
    val localRoot: File,
    remoteRoot: String,
    private val stateFile: File,
    private val deviceName: String = "Android",
) {
    val remoteRoot: String = RemotePath.normalize(remoteRoot)
    private val mutex = Mutex()
    @Volatile private var state: SyncState = runCatching {
        NoteJson.decodeFromString(SyncState.serializer(), stateFile.readText())
    }.getOrDefault(SyncState())

    init {
        localRoot.mkdirs()
    }

    /** The running pass is quick: check the NAS before overwriting or deleting there. */
    private var verifying = false
    /** Folders this pass created on the NAS (nothing in them can be unknown). */
    private val freshDirectories = HashSet<String>()

    fun currentState(): SyncState = state
    fun conflicts(): List<SyncConflict> = state.conflicts.values.sortedBy { it.path }
    /** When the whole NAS folder was last listed (null: never). */
    val lastFullScan: Instant? get() = state.lastFullScan

    private fun saveState() {
        runCatching { writeAtomically(stateFile, NoteJson.encodeToString(SyncState.serializer(), state).toByteArray()) }
    }

    private fun remotePath(rel: String) = RemotePath.join(remoteRoot, rel)
    private fun localFile(rel: String) = localRoot.resolveRemote(rel)

    private fun setRecord(path: String, record: SyncRecord?) {
        state = state.copy(records = if (record == null) state.records - path else state.records + (path to record))
    }

    fun scanLocal(): Map<String, LocalEntry> {
        val out = HashMap<String, LocalEntry>()
        val queue = ArrayDeque(listOf("/"))
        while (queue.isNotEmpty()) {
            val dir = queue.removeFirst()
            for (f in localFile(dir).listFiles() ?: emptyArray()) {
                if (FileNaming.isIgnored(f.name)) continue
                val rel = RemotePath.join(dir, f.name)
                out[rel] = entry(rel, f)
                if (f.isDirectory) queue.add(rel)
            }
        }
        return out
    }

    private fun entry(rel: String, f: File) =
        LocalEntry(rel, f.isDirectory, if (f.isFile) f.length() else 0, Instant.ofEpochMilli(f.lastModified()))

    private fun localEntry(rel: String): LocalEntry? = localFile(rel).takeIf { it.exists() }?.let { entry(rel, it) }

    private suspend fun scanRemote(): Map<String, RemoteItem> {
        if (remote.stat(remoteRoot) == null) {
            if (state.records.isEmpty()) remote.createDirectory(remoteRoot)
            else throw SyncException.RemoteFolderMissing(remoteRoot)
        }
        val out = HashMap<String, RemoteItem>()
        for (item in remote.listRecursive(remoteRoot)) {
            val rel = RemotePath.relative(item.path, remoteRoot) ?: continue
            if (rel == "/") continue
            if (RemotePath.components(rel).any(FileNaming::isIgnored)) continue
            out[rel] = item.copy(path = rel)
        }
        return out
    }

    // Change feed

    private val feedFolder: String get() = remotePath("/" + ChangeJournal.FOLDER_NAME)
    private fun tmpFile(): File = File(File(localRoot, ".sync-tmp").apply { mkdirs() }, newId())

    private class Feed(val paths: Set<String>, val cursors: Map<String, FeedCursor>)

    /**
     * Reads the other devices' journals: the paths they changed since the last read, and the
     * cursors to remember once those paths have been looked at.
     * `strict`: fail when a journal cannot tell everything that happened (quick pass).
     */
    private suspend fun readFeed(strict: Boolean): Feed {
        val listing = try {
            remote.list(feedFolder)
        } catch (e: RemoteException.NotFound) {
            // No feed yet. A missing sync folder is for the full pass to report.
            if (strict && remote.stat(remoteRoot) == null) throw FeedUnusable()
            emptyList()
        }
        val paths = HashSet<String>()
        val cursors = HashMap<String, FeedCursor>()
        val own = state.deviceId + ".json"
        for (item in listing) {
            if (item.isDirectory || !item.name.endsWith(".json") || item.name == own) continue
            val seen = state.feedSeen[item.name]
            if (seen != null && seen.sig == item.signature) continue
            val tmp = tmpFile()
            val journal = try {
                remote.download(item.path, tmp)
                NoteJson.decodeFromString(ChangeJournal.serializer(), tmp.readText())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (strict) throw FeedUnusable()
                null   // half-written or foreign file; read it next time
            } finally {
                tmp.delete()
            }
            if (journal == null) continue
            val changed = journal.changesAfter(seen?.seq ?: 0)
            if (changed != null) changed.mapTo(paths) { RemotePath.normalize(it) }
            else if (strict) throw FeedUnusable()
            cursors[item.name] = FeedCursor(item.signature, journal.seq)
        }
        return Feed(paths, cursors)
    }

    /** Looks at `paths` on the NAS and brings the snapshot up to date with what is there. */
    private suspend fun refresh(paths: Set<String>, snapshot: MutableMap<String, RemoteStamp>) {
        fun drop(path: String) {
            snapshot.keys.removeAll { RemotePath.isAncestor(path, it) }
        }
        fun put(path: String, item: RemoteItem) {
            val old = snapshot[path]
            if (old != null && old.d != item.isDirectory) drop(path)
            snapshot[path] = RemoteStamp.of(item)
            // It exists, so the folders above it do too.
            var parent = RemotePath.parent(path)
            while (parent != "/" && snapshot[parent]?.d != true) {
                snapshot[parent] = RemoteStamp(true)
                parent = RemotePath.parent(parent)
            }
        }
        val wanted = paths.filter { it != "/" && RemotePath.components(it).none(FileNaming::isIgnored) }
        for ((parent, children) in wanted.groupBy { RemotePath.parent(it) }) {
            coroutineContext.ensureActive()
            if (children.size > 2) {
                // Many changes in one folder (a notebook's pages): one listing instead of many lookups.
                val listed = try {
                    remote.list(remotePath(parent))
                } catch (e: RemoteException.NotFound) {
                    null
                }
                if (listed == null) {
                    if (parent != "/") drop(parent)
                    continue
                }
                val byPath = HashMap<String, RemoteItem>()
                for (item in listed) RemotePath.relative(item.path, remoteRoot)?.let { byPath[it] = item }
                for (child in children) {
                    val item = byPath[child]
                    if (item != null) put(child, item) else drop(child)
                }
            } else {
                for (child in children) {
                    val item = remote.stat(remotePath(child))
                    if (item != null) put(child, item) else drop(child)
                }
            }
        }
    }

    /** The NAS side for a quick pass: the snapshot, updated from the change feed. */
    private suspend fun scanRemoteQuickly(): Map<String, RemoteItem> {
        val snapshot = HashMap(state.remote ?: throw FeedUnusable())
        val feed = readFeed(true)
        if (feed.paths.isNotEmpty()) {
            try {
                refresh(feed.paths, snapshot)
            } catch (e: CancellationException) {
                throw e
            } catch (e: RemoteException) {
                if (e.stopsSync) throw e
                throw FeedUnusable()
            }
        }
        if (feed.cursors.isNotEmpty()) {
            state = state.copy(remote = snapshot, feedSeen = state.feedSeen + feed.cursors)
            saveState()
        }
        return snapshot.mapValues { (path, stamp) -> stamp.item(path) }
    }

    /**
     * Notes a change this device made on the NAS: in the snapshot (`item` null = gone) and in
     * the journal other devices read.
     */
    private fun remoteDidChange(path: String, item: RemoteItem?) {
        val snapshot = state.remote?.let { old ->
            if (item != null) old + (path to RemoteStamp.of(item))
            else old.filterKeys { !RemotePath.isAncestor(path, it) }
        }
        val journal = (state.journal ?: ChangeJournal(device = state.deviceId, name = deviceName)).record(path)
        state = state.copy(remote = snapshot, journal = journal, journalDirty = true)
    }

    /**
     * Uploads this device's journal when it has news (best effort: a read-only NAS simply has
     * no feed, and other devices fall back to full passes).
     */
    private suspend fun publishJournal() {
        if (!state.journalDirty && state.feedReady) return
        val journal = state.journal ?: ChangeJournal(device = state.deviceId, name = deviceName)
        val tmp = tmpFile()
        try {
            // Servers without ETags tell versions apart by size and whole-second time, so two
            // versions written within a second must differ in size.
            val padded = journal.copy(pad = " ".repeat(journal.seq % 61))
            tmp.writeText(NoteJson.encodeToString(ChangeJournal.serializer(), padded))
            if (!state.feedReady) remote.createDirectory(feedFolder)
            remote.upload(tmp, RemotePath.join(feedFolder, journal.fileName), null)
            state = state.copy(journal = journal, journalDirty = false, feedReady = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            state = state.copy(feedReady = false)
        } finally {
            tmp.delete()
        }
        saveState()
    }

    /**
     * Quick passes only: throws `SnapshotStale` when the NAS does not hold at `path` what the
     * snapshot says, i.e. something changed there that no journal mentioned.
     */
    private suspend fun verifySnapshot(path: String, known: RemoteItem?, deleting: Boolean) {
        if (!verifying) return
        if (known == null) {
            // Believed new on the NAS. Inside a folder this pass created there is nothing to find.
            if (RemotePath.parent(path) in freshDirectories) return
            if (remote.stat(remotePath(path)) != null) throw SnapshotStale()
            return
        }
        if (known.isDirectory) {
            if (!deleting) return
            val expected = HashMap<String, String>()
            for ((key, stamp) in state.remote.orEmpty()) {
                if (key != path && RemotePath.isAncestor(path, key)) expected[key] = stamp.item(key).signature
            }
            val listed = try {
                remote.listRecursive(remotePath(path))
            } catch (e: RemoteException.NotFound) {
                return   // already gone
            }
            val actual = HashMap<String, String>()
            for (item in listed) {
                val rel = RemotePath.relative(item.path, remoteRoot) ?: continue
                if (RemotePath.components(rel).any(FileNaming::isIgnored)) continue
                actual[rel] = item.signature
            }
            if (actual != expected) throw SnapshotStale()
        } else {
            val actual = remote.stat(remotePath(path))
            if (actual != null && actual.signature != known.signature) throw SnapshotStale()
        }
    }

    /** One sync pass. `busy` holds library paths of notebooks open for editing. */
    suspend fun run(options: SyncOptions, busy: Set<String> = emptySet(), mode: SyncMode = SyncMode.FULL,
                    progress: ((SyncProgress) -> Unit)? = null): SyncReport =
        mutex.withLock {
            withContext(Dispatchers.IO) {
                try {
                    runLocked(options, busy, mode, progress, false)
                } catch (e: SnapshotStale) {
                    // The quick pass met something on the NAS it did not know about.
                    state = state.copy(remote = null)
                    saveState()
                    runLocked(options, busy, SyncMode.FULL, progress, false)
                }
            }
        }

    private suspend fun runLocked(options: SyncOptions, busy: Set<String>, mode: SyncMode,
                                  progress: ((SyncProgress) -> Unit)?, followUp: Boolean): SyncReport {
        progress?.invoke(SyncProgress(SyncProgress.Phase.SCANNING, 0, 0, null))
        if (state.journalDirty) publishJournal()   // left over from an interrupted pass

        var scanned: Map<String, RemoteItem>? = null
        if (mode == SyncMode.QUICK && state.remote != null) {
            scanned = try {
                scanRemoteQuickly()
            } catch (e: FeedUnusable) {
                null
            }
        }
        val quick = scanned != null
        val remoteItems: Map<String, RemoteItem>
        if (scanned != null) {
            remoteItems = scanned
        } else {
            // Journals are read before the listing, so nothing written in between is missed.
            val feed = try {
                readFeed(false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            remoteItems = scanRemote()
            // Safety: never turn "the NAS answered with nothing" into "delete everything here".
            val knownRemote = state.records.values.count { it.remoteSig != null }
            if (remoteItems.isEmpty() && knownRemote >= 5) throw SyncException.SuspiciousEmptyRemote()
            state = state.copy(
                remote = remoteItems.mapValues { RemoteStamp.of(it.value) },
                lastFullScan = Instant.now(),
                feedSeen = state.feedSeen + (feed?.cursors ?: emptyMap()),
            )
        }
        verifying = quick
        freshDirectories.clear()
        val localItems = scanLocal()

        // A wiped mirror re-downloads instead of deleting the NAS copy.
        val knownLocal = state.records.values.count { it.localSig != null }
        if (localItems.isEmpty() && knownLocal >= 5) state = state.copy(records = emptyMap())

        val resolutions = HashMap(state.resolutions)
        if (options.keepBothOnConflict) {
            for (path in state.conflicts.keys) resolutions.putIfAbsent(path, ConflictResolution.KEEP_BOTH)
        }

        val plan = SyncPlanner.plan(localItems, remoteItems, state.records, busy, resolutions, options.downloadOnDemand)
        val report = SyncReport(fullScan = !quick)
        val transfers = plan.actions.count { it.phase != 4 }
        var done = 0
        var madeCopies = false

        for (action in plan.actions) {
            coroutineContext.ensureActive()
            if (action.phase != 4) {
                progress?.invoke(SyncProgress(SyncProgress.Phase.TRANSFERRING, done, transfers, RemotePath.name(action.path)))
            }
            try {
                withRetry { execute(action, remoteItems, report) }
                if (action is SyncAction.ConflictCopy) madeCopies = true
            } catch (e: CancellationException) {
                saveState()
                throw e
            } catch (e: SnapshotStale) {
                saveState()
                throw e
            } catch (e: RemoteException) {
                if (e.stopsSync) {
                    saveState()
                    publishJournal()
                    throw e   // credentials / certificate / full-disk problems stop the whole sync
                }
                report.errors += "${action.path.trimStart('/')}: ${e.message}"
            } catch (e: Exception) {
                report.errors += "${action.path.trimStart('/')}: ${e.message}"
            }
            if (action.phase != 4) {
                done += 1
                if (done % 10 == 0) saveState()
            }
        }

        // Resolutions that were applied are consumed; new conflicts are remembered.
        var newResolutions = state.resolutions
        var oldConflicts = state.conflicts
        for (root in resolutions.keys) {
            if (busy.any { RemotePath.isAncestor(it, root) }) continue
            newResolutions = newResolutions - root
            oldConflicts = oldConflicts - root
        }
        val conflicts = plan.conflicts.associate { c -> c.path to (oldConflicts[c.path] ?: c) }
        state = state.copy(resolutions = newResolutions, conflicts = conflicts, lastSync = Instant.now())
        saveState()
        publishJournal()

        report.conflicts = conflicts.values.sortedBy { it.path }
        report.finished = Instant.now()
        progress?.invoke(SyncProgress(SyncProgress.Phase.FINISHED, transfers, transfers, null))

        val autoResolve = options.keepBothOnConflict && plan.conflicts.isNotEmpty()
        if (!followUp && (madeCopies || autoResolve)) {
            // Upload conflict copies right away / settle new conflicts as "keep both".
            // The NAS was just looked at, so the follow-up works from the snapshot.
            val next = runLocked(options, busy, SyncMode.QUICK, null, true)
            report.uploaded += next.uploaded
            report.downloaded += next.downloaded
            report.changedLocalPaths += next.changedLocalPaths
            report.conflicts = next.conflicts
            report.errors += next.errors
        }
        return report
    }

    /**
     * Retries an action after transient failures (Android drops sockets when the app pauses or
     * the network changes: "Software caused connection abort"). Every action is idempotent.
     */
    private suspend fun withRetry(block: suspend () -> Unit) {
        var attempt = 0
        while (true) {
            try {
                block()
                return
            } catch (e: RemoteException) {
                if (!e.isTransient || attempt >= 2) throw e
                attempt += 1
                kotlinx.coroutines.delay(1000L * attempt)
            }
        }
    }

    private suspend fun execute(action: SyncAction, remoteItems: Map<String, RemoteItem>, report: SyncReport) {
        val p = action.path
        when (action) {
            is SyncAction.MakeRemoteDirectory -> {
                if (verifying && remoteItems[p] == null) {
                    // A folder nobody journaled: its contents are unknown.
                    if (remote.stat(remotePath(p)) != null) throw SnapshotStale()
                    freshDirectories += p
                }
                remote.createDirectory(remotePath(p))
                setRecord(p, SyncRecord(true, "dir", "dir"))
                remoteDidChange(p, RemoteItem(p, true))
            }
            is SyncAction.MakeLocalDirectory -> {
                localFile(p).mkdirs()
                setRecord(p, SyncRecord(true, "dir", "dir"))
                report.changedLocalPaths += p
            }
            is SyncAction.Upload -> {
                val entry = localEntry(p) ?: return   // vanished meanwhile
                verifySnapshot(p, remoteItems[p], deleting = false)
                val item = remote.upload(localFile(p), remotePath(p), entry.modified) ?: remote.stat(remotePath(p))
                setRecord(p, SyncRecord(false, entry.signature, item?.signature, item?.size ?: entry.size, item?.modified))
                remoteDidChange(p, item?.copy(path = p) ?: RemoteItem(p, false, entry.size, entry.modified))
                report.uploaded += 1
            }
            is SyncAction.Download -> {
                val item = remoteItems[p] ?: return
                downloadFile(p, item)
                report.downloaded += 1
                report.changedLocalPaths += p
            }
            is SyncAction.DeleteRemote -> {
                verifySnapshot(p, remoteItems[p], deleting = true)
                remote.delete(remotePath(p))
                removeRecords(p)
                remoteDidChange(p, null)
                report.deletedRemote += 1
            }
            is SyncAction.DeleteLocal -> {
                localFile(p).deleteRecursively()
                removeRecords(p)
                report.deletedLocal += 1
                report.changedLocalPaths += p
            }
            is SyncAction.Placeholder -> {
                val item = remoteItems[p] ?: return
                setRecord(p, SyncRecord(false, null, item.signature, item.size, item.modified))
            }
            is SyncAction.Adopt -> {
                val item = remoteItems[p] ?: return
                val entry = localEntry(p) ?: return
                setRecord(p, SyncRecord(item.isDirectory, entry.signature, item.signature, item.size, item.modified))
            }
            is SyncAction.Forget -> setRecord(p, null)
            is SyncAction.ConflictCopy -> {
                makeConflictCopy(p)
                report.changedLocalPaths += RemotePath.parent(p)
            }
        }
    }

    private fun removeRecords(prefix: String) {
        state = state.copy(records = state.records.filterKeys { !RemotePath.isAncestor(prefix, it) })
    }

    private suspend fun downloadFile(rel: String, item: RemoteItem) {
        val tmp = tmpFile()
        try {
            remote.download(remotePath(rel), tmp)
            val dest = localFile(rel)
            dest.parentFile?.mkdirs()
            if (dest.exists()) dest.deleteRecursively()
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
            }
            item.modified?.let { dest.setLastModified(it.toEpochMilli()) }
            val entry = localEntry(rel)
            setRecord(rel, SyncRecord(false, entry?.signature, item.signature, item.size, item.modified))
        } finally {
            tmp.delete()
        }
    }

    private fun makeConflictCopy(rel: String) {
        val source = localFile(rel)
        if (!source.exists()) return
        val parent = RemotePath.parent(rel)
        val copyName = FileNaming.conflictCopyName(RemotePath.name(rel), deviceName)
        val library = LibraryFileSystem(localRoot)
        if (NotebookPackage.isPackage(source)) {
            NotebookPackage(source).duplicate(localFile(parent), FileNaming.split(copyName).first)
        } else {
            val (base, ext) = FileNaming.split(copyName)
            val name = FileNaming.unique(base, ext) { library.exists(RemotePath.join(parent, it)) }
            source.copyTo(localFile(RemotePath.join(parent, name)))
        }
    }

    /** Online-only files directly inside `folder`. */
    fun placeholders(folder: String): List<LibraryEntry> {
        val dir = RemotePath.normalize(folder)
        return state.records.mapNotNull { (path, record) ->
            if (!record.isPlaceholder || RemotePath.parent(path) != dir || localFile(path).exists()) null
            else LibraryEntry(path, LibraryItemKind.classify(RemotePath.name(path), false), record.remoteModified,
                record.remoteSize, isPlaceholder = true)
        }
    }

    /** Online-only files whose name contains `query`. */
    fun searchPlaceholders(query: String): List<LibraryEntry> =
        state.records.mapNotNull { (path, record) ->
            if (!record.isPlaceholder || !RemotePath.name(path).contains(query, ignoreCase = true)) null
            else LibraryEntry(path, LibraryItemKind.classify(RemotePath.name(path), false), record.remoteModified,
                record.remoteSize, isPlaceholder = true)
        }

    /** Downloads an online-only file so it can be opened. */
    suspend fun materialize(path: String): File = mutex.withLock {
        withContext(Dispatchers.IO) {
            val rel = RemotePath.normalize(path)
            val record = state.records[rel]
            if (record != null && !record.isPlaceholder && localFile(rel).exists()) return@withContext localFile(rel)
            val item = remote.stat(remotePath(rel)) ?: throw RemoteException.NotFound(rel)
            downloadFile(rel, item.copy(path = rel))
            state.remote?.let { state = state.copy(remote = it + (rel to RemoteStamp.of(item))) }
            saveState()
            localFile(rel)
        }
    }

    /** Deletes an online-only file on the NAS. */
    suspend fun deletePlaceholder(path: String) = mutex.withLock {
        withContext(Dispatchers.IO) {
            val rel = RemotePath.normalize(path)
            remote.delete(remotePath(rel))
            setRecord(rel, null)
            remoteDidChange(rel, null)
            saveState()
            publishJournal()
        }
    }

    /** Frees space: removes the local copy of a downloaded file but keeps it on the NAS. */
    suspend fun evict(path: String) = mutex.withLock {
        val rel = RemotePath.normalize(path)
        val record = state.records[rel] ?: return@withLock
        if (record.isDirectory || FileNaming.packageRoot(rel) != null) return@withLock
        val entry = localEntry(rel)
        if (entry != null && entry.signature != record.localSig) return@withLock   // unsynced edits
        localFile(rel).delete()
        setRecord(rel, record.copy(localSig = null))
        saveState()
    }

    /** Chooses how a conflict is settled; applied by the next `run`. */
    suspend fun resolve(path: String, resolution: ConflictResolution) = mutex.withLock {
        state = state.copy(resolutions = state.resolutions + (RemotePath.normalize(path) to resolution))
        saveState()
    }

    /** Forgets everything (e.g. when the sync folder changes). */
    suspend fun reset() = mutex.withLock {
        // The journal keeps its numbering: other devices remember how far they read it.
        state = SyncState(deviceId = state.deviceId, journal = state.journal, journalDirty = state.journalDirty)
        saveState()
    }
}
