package com.lemon7679.note.core

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.random.Random

/** End-to-end: two devices syncing through a "NAS" that is a temp folder (as in note-ipad). */
class SyncEngineTest {
    private lateinit var dir: File
    private lateinit var nas: LocalDirectoryFileSystem
    private val options = SyncOptions(downloadOnDemand = true)

    @Before fun setUp() {
        dir = Files.createTempDirectory("note-sync").toFile()
        nas = LocalDirectoryFileSystem(File(dir, "nas"))
    }

    @After fun tearDown() {
        dir.deleteRecursively()
    }

    private fun device(name: String, remote: RemoteFileSystem = nas): Pair<SyncEngine, LibraryFileSystem> {
        val root = File(dir, "device-$name")
        return SyncEngine(remote, root, "/home/Notes", File(dir, "state-$name.json"), name) to LibraryFileSystem(root)
    }

    private fun bump(f: File, text: String) {
        f.writeText(text)
        // Make sure the signature changes even on coarse file-system clocks.
        f.setLastModified(System.currentTimeMillis() + Random.nextLong(10_000, 1_000_000))
    }

    @Test fun notebookTravelsBetweenDevices() = runBlocking {
        val (engineA, libA) = device("A")
        val (engineB, libB) = device("B")
        val folder = libA.createFolder("강의", "/")
        val doc = NotebookDocument.create("선형대수", pageCount = 2)
        val pkg = NotebookPackage.create(libA.file(folder), doc)
        pkg.writeInk(ByteArray(100) { 1 }, doc.pages[0].id)

        val first = engineA.run(options)
        assertEquals(2, first.uploaded)   // document.json + one page
        assertTrue(first.errors.toString(), first.errors.isEmpty())
        assertNotNull(nas.stat("/home/Notes/강의/선형대수.inknote/document.json"))

        val second = engineB.run(options)
        assertEquals(2, second.downloaded)
        val pkgB = NotebookPackage(libB.file("/강의/선형대수.inknote"))
        assertEquals(doc.id, pkgB.readDocument().id)

        bump(pkgB.inkFile(doc.pages[0].id), "x".repeat(200))
        assertEquals(1, engineB.run(options).uploaded)
        assertEquals(1, engineA.run(options).downloaded)
        assertEquals(200, pkg.readInk(doc.pages[0].id)?.size)
        assertEquals(0, engineA.run(options).transferred)

        libA.delete("/강의/선형대수.inknote")
        engineA.run(options)
        assertEquals(1, engineB.run(options).deletedLocal)
        assertFalse(libB.exists("/강의/선형대수.inknote"))
    }

    @Test fun conflictIsReportedThenKeptBoth() = runBlocking {
        val (engineA, libA) = device("A")
        val (engineB, libB) = device("B")
        val doc = NotebookDocument.create("보고서")
        val pkgA = NotebookPackage.create(libA.root, doc)
        engineA.run(options)
        engineB.run(options)
        val pkgB = NotebookPackage(libB.file("/보고서.inknote"))

        bump(pkgA.inkFile(doc.pages[0].id), "from A")
        bump(pkgB.inkFile(doc.pages[0].id), "from B, longer")
        engineA.run(options)
        val report = engineB.run(options)
        assertEquals(listOf("/보고서.inknote"), report.conflicts.map { it.path })
        assertEquals(1, engineB.conflicts().size)

        engineB.resolve("/보고서.inknote", ConflictResolution.KEEP_BOTH)
        val resolved = engineB.run(options)
        assertTrue(resolved.conflicts.isEmpty())
        assertEquals("from A", pkgB.readInk(doc.pages[0].id)?.decodeToString())
        val names = libB.list("/").map { it.fileName }.sorted()
        assertEquals(names.toString(), 2, names.size)
        val copy = names.first { it.contains("충돌 사본") }
        assertNotEquals(doc.id, NotebookPackage(libB.file("/$copy")).readDocument().id)
        assertNotNull(nas.stat(RemotePath.join("/home/Notes", "$copy/document.json")))
        assertTrue(engineB.conflicts().isEmpty())
    }

    @Test fun pdfsAreOnDemand() = runBlocking {
        val (engineA, libA) = device("A")
        val (engineB, libB) = device("B")
        libA.file("/강의자료.pdf").writeBytes(ByteArray(1000) { 7 })
        engineA.run(options)
        engineB.run(options)
        assertFalse(libB.exists("/강의자료.pdf"))
        val placeholders = engineB.placeholders("/")
        assertEquals(listOf("강의자료.pdf"), placeholders.map { it.fileName })
        assertTrue(placeholders[0].isPlaceholder)
        assertEquals(1000L, placeholders[0].size)

        assertEquals(1000L, engineB.materialize("/강의자료.pdf").length())
        assertTrue(engineB.placeholders("/").isEmpty())
        assertEquals(0, engineB.run(options).transferred)

        engineB.evict("/강의자료.pdf")
        assertFalse(libB.exists("/강의자료.pdf"))
        assertEquals(1, engineB.placeholders("/").size)
        assertEquals(0, engineB.run(options).deletedRemote)   // evicting is not deleting
    }

    @Test fun emptyNasIsNotMirroredAsMassDeletion() = runBlocking {
        val (engineA, libA) = device("A")
        repeat(6) { libA.file("/f$it.txt").writeText("$it") }
        engineA.run(options)
        repeat(6) { nas.delete("/home/Notes/f$it.txt") }
        try {
            engineA.run(options)
            fail("expected the safety stop")
        } catch (e: SyncException.SuspiciousEmptyRemote) {
            assertEquals(6, libA.list("/").size)
        }
    }

    @Test fun missingRemoteFolderAfterSetupIsAnError() = runBlocking {
        val (engineA, libA) = device("A")
        libA.file("/a.txt").writeText("x")
        engineA.run(options)
        nas.delete("/home/Notes")
        try {
            engineA.run(options)
            fail("expected an error")
        } catch (e: SyncException.RemoteFolderMissing) {
            assertTrue(libA.exists("/a.txt"))
        }
    }

    // Quick passes (change feed)

    @Test fun quickPassFollowsTheChangeFeed() = runBlocking {
        val counter = CountingFileSystem(nas)
        val (engineA, libA) = device("A", counter)
        val (engineB, libB) = device("B")
        val doc = NotebookDocument.create("선형대수", pageCount = 5)
        val pkgA = NotebookPackage.create(libA.root, doc)
        for (page in doc.pages) pkgA.writeInk(ByteArray(100) { 1 }, page.id)
        // The first pass has nothing to go by and lists the NAS, whatever was asked for.
        val first = engineA.run(options, mode = SyncMode.QUICK)
        assertTrue(first.fullScan)
        assertEquals(6, first.uploaded)
        val firstB = engineB.run(options, mode = SyncMode.QUICK)
        assertTrue(firstB.fullScan)
        assertEquals(6, firstB.downloaded)
        val pkgB = NotebookPackage(libB.file("/선형대수.inknote"))
        engineA.run(options, mode = SyncMode.QUICK)   // A meets B's (empty) journal

        // Nothing changed anywhere: one listing of the feed folder, nothing else.
        counter.reset()
        val idle = engineA.run(options, mode = SyncMode.QUICK)
        assertFalse(idle.fullScan)
        assertEquals(0, idle.transferred)
        assertEquals(1, counter.lists)
        assertEquals(0, counter.recursiveLists)
        assertEquals(0, counter.stats)
        assertEquals(0, counter.downloads)

        // One page edited on B arrives on A without A walking the NAS folder.
        bump(pkgB.inkFile(doc.pages[2].id), "x".repeat(200))
        val up = engineB.run(options, mode = SyncMode.QUICK)
        assertFalse(up.fullScan)
        assertEquals(1, up.uploaded)
        counter.reset()
        val down = engineA.run(options, mode = SyncMode.QUICK)
        assertFalse(down.fullScan)
        assertEquals(1, down.downloaded)
        assertEquals(200, pkgA.readInk(doc.pages[2].id)?.size)
        assertEquals(0, counter.recursiveLists)
        assertEquals(1, counter.lists)
        assertEquals(1, counter.stats)

        // A whole new notebook, then its deletion, travel the same way.
        val other = NotebookDocument.create("새 노트", pageCount = 4)
        val otherB = NotebookPackage.create(libB.root, other)
        for (page in other.pages) otherB.writeInk(ByteArray(50) { 2 }, page.id)
        engineB.run(options, mode = SyncMode.QUICK)
        counter.reset()
        val created = engineA.run(options, mode = SyncMode.QUICK)
        assertFalse(created.fullScan)
        assertEquals(5, created.downloaded)
        assertEquals(0, counter.recursiveLists)
        assertEquals(other.id, NotebookPackage(libA.file("/새 노트.inknote")).readDocument().id)

        libB.delete("/새 노트.inknote")
        val removed = engineB.run(options, mode = SyncMode.QUICK)
        assertFalse(removed.fullScan)
        assertEquals(1, removed.deletedRemote)
        val gone = engineA.run(options, mode = SyncMode.QUICK)
        assertFalse(gone.fullScan)
        assertEquals(1, gone.deletedLocal)
        assertFalse(libA.exists("/새 노트.inknote"))

        // Both sides agree with a full look at the NAS.
        val checkA = engineA.run(options)
        val checkB = engineB.run(options)
        assertEquals(0, checkA.transferred)
        assertEquals(0, checkB.transferred)
        assertTrue(checkA.conflicts.isEmpty() && checkB.conflicts.isEmpty())
    }

    @Test fun quickPassReportsConflicts() = runBlocking {
        val (engineA, libA) = device("A")
        val (engineB, libB) = device("B")
        val eager = options.copy(downloadOnDemand = false)
        libA.file("/a.txt").writeText("v1")
        engineA.run(eager)
        engineB.run(eager)
        bump(libA.file("/a.txt"), "from A")
        bump(libB.file("/a.txt"), "from B, longer")
        engineA.run(eager, mode = SyncMode.QUICK)
        val report = engineB.run(eager, mode = SyncMode.QUICK)
        assertFalse(report.fullScan)
        assertEquals(listOf("/a.txt"), report.conflicts.map { it.path })
        // Still a conflict on the next quick pass (the snapshot remembers the NAS version).
        val again = engineB.run(eager, mode = SyncMode.QUICK)
        assertEquals(listOf("/a.txt"), again.conflicts.map { it.path })
        assertEquals(0, again.uploaded)
        engineB.resolve("/a.txt", ConflictResolution.KEEP_REMOTE)
        val resolved = engineB.run(eager, mode = SyncMode.QUICK)
        assertTrue(resolved.conflicts.isEmpty())
        assertEquals("from A", libB.file("/a.txt").readText())
    }

    @Test fun quickPassDoesNotOverwriteChangesMadeOutsideTheApp() = runBlocking {
        val (engineA, libA) = device("A")
        libA.file("/a.txt").writeText("v1")
        libA.file("/b.txt").writeText("keep")
        engineA.run(options)
        // Edited on the NAS directly (File Station, a PC…): no journal mentions it.
        val nasRoot = File(dir, "nas/home/Notes")
        bump(File(nasRoot, "a.txt"), "edited on the NAS")
        File(nasRoot, "c.txt").writeText("new on the NAS")

        // A quick pass cannot know…
        val blind = engineA.run(options, mode = SyncMode.QUICK)
        assertFalse(blind.fullScan)
        assertEquals(0, blind.transferred)
        // …but before it overwrites the file it checks, and switches to a full pass.
        bump(libA.file("/a.txt"), "edited here")
        val report = engineA.run(options, mode = SyncMode.QUICK)
        assertTrue(report.fullScan)
        assertEquals(0, report.uploaded)
        assertEquals(listOf("/a.txt"), report.conflicts.map { it.path })
        assertEquals("edited on the NAS", File(nasRoot, "a.txt").readText())
        assertEquals(listOf("c.txt"), engineA.placeholders("/").map { it.fileName })
    }

    @Test fun quickPassChecksBeforeDeletingAFolderOnTheNas() = runBlocking {
        val (engineA, libA) = device("A")
        val folder = libA.createFolder("강의", "/")
        libA.file("$folder/a.txt").writeText("x")
        engineA.run(options)
        File(dir, "nas/home/Notes/강의/b.txt").writeText("added on the NAS")
        libA.delete(folder)
        val report = engineA.run(options, mode = SyncMode.QUICK)
        assertTrue(report.fullScan)
        // The folder survives because something in it changed on the NAS.
        assertNotNull(nas.stat("/home/Notes/강의/b.txt"))
    }

    @Test fun olderStateFileKeepsItsRecords() {
        val json = """
            {"version":1,"records":{"/a.txt":{"isDirectory":false,"localSig":"2:1000","remoteSig":"s:2:1","remoteSize":2}},
             "conflicts":{},"resolutions":{}}
        """
        val state = NoteJson.decodeFromString(SyncState.serializer(), json)
        assertEquals("s:2:1", state.records["/a.txt"]?.remoteSig)
        assertEquals(null, state.remote)
        assertTrue(state.deviceId.isNotEmpty())
        assertEquals(state, NoteJson.decodeFromString(SyncState.serializer(), NoteJson.encodeToString(SyncState.serializer(), state)))
    }

    @Test fun journalKeepsTheLatestEntryPerPathAndKnowsItsReach() {
        var journal = ChangeJournal(device = "d", name = "Android").record("/a").record("/b").record("/a")
        assertEquals(listOf("/b", "/a"), journal.entries.map { it.p })
        assertEquals(3, journal.seq)
        assertEquals(listOf("/b", "/a"), journal.changesAfter(0))
        assertEquals(listOf("/a"), journal.changesAfter(2))
        assertEquals(emptyList<String>(), journal.changesAfter(3))
        assertEquals(null, journal.changesAfter(9))   // a journal that started over

        repeat(ChangeJournal.MAX_ENTRIES + 10) { journal = journal.record("/f$it") }
        assertEquals(ChangeJournal.MAX_ENTRIES, journal.entries.size)
        assertEquals(null, journal.changesAfter(3))   // too far back: entries were dropped
        assertEquals(ChangeJournal.MAX_ENTRIES, journal.changesAfter(journal.first - 1)?.size)
        assertEquals(listOf("/f${ChangeJournal.MAX_ENTRIES + 9}"), journal.changesAfter(journal.seq - 1))
    }

    @Test fun journalFormatIsSharedWithIpad() {
        // As written by the iPad app (JSONEncoder: compact, every key present).
        val json = """{"format":1,"device":"abc","name":"iPad","seq":7,"first":3,"entries":[{"s":3,"p":"/a.pdf"},{"s":7,"p":"/n.inknote/pages/1.ink"}],"pad":"   ","future":true}"""
        val journal = NoteJson.decodeFromString(ChangeJournal.serializer(), json)
        assertEquals("abc.json", journal.fileName)
        assertEquals(listOf("/a.pdf", "/n.inknote/pages/1.ink"), journal.changesAfter(2))
        assertEquals(null, journal.changesAfter(1))
        // What this app writes holds every key the iPad decoder requires.
        val written = NoteJson.encodeToString(ChangeJournal.serializer(), ChangeJournal(device = "d", name = "n"))
        for (key in listOf("format", "device", "name", "seq", "first", "entries")) assertTrue(key, written.contains("\"$key\""))
    }

    @Test fun remoteStampKeepsTheSignature() {
        val time = java.time.Instant.ofEpochMilli(1_790_000_000_999)
        for (item in listOf(RemoteItem("/a", false, 12, time), RemoteItem("/a", false, 12, time, "v2"), RemoteItem("/a", true))) {
            assertEquals(item.signature, RemoteStamp.of(item).item("/a").signature)
        }
    }
}

/** Counts the requests a sync pass makes. */
class CountingFileSystem(private val base: RemoteFileSystem) : RemoteFileSystem {
    private val counts = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private fun count(key: String) {
        counts.merge(key, 1, Int::plus)
    }

    fun reset() = counts.clear()
    val lists: Int get() = counts["list"] ?: 0
    val recursiveLists: Int get() = counts["listRecursive"] ?: 0
    val stats: Int get() = counts["stat"] ?: 0
    val downloads: Int get() = counts["download"] ?: 0

    override suspend fun list(path: String): List<RemoteItem> {
        count("list")
        return base.list(path)
    }

    override suspend fun listRecursive(path: String): List<RemoteItem> {
        count("listRecursive")
        return base.listRecursive(path)
    }

    override suspend fun stat(path: String): RemoteItem? {
        count("stat")
        return base.stat(path)
    }

    override suspend fun download(path: String, to: File) {
        count("download")
        base.download(path, to)
    }

    override suspend fun upload(from: File, path: String, modified: java.time.Instant?) = base.upload(from, path, modified)
    override suspend fun createDirectory(path: String) = base.createDirectory(path)
    override suspend fun delete(path: String) = base.delete(path)
    override suspend fun move(from: String, to: String) = base.move(from, to)
    override suspend fun testConnection(probeWrite: Boolean, folder: String) = base.testConnection(probeWrite, folder)
}
