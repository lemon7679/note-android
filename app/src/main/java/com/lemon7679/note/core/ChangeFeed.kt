package com.lemon7679.note.core

import kotlinx.serialization.Serializable
import java.time.Instant

/** How much of the NAS a sync pass looks at. */
enum class SyncMode {
    /**
     * Lists the whole NAS folder. Also notices changes made outside the app (File Station,
     * a PC…). Slow on a big library: one request per folder.
     */
    FULL,

    /**
     * Reads only the change feed other devices leave on the NAS and checks the paths named
     * there; everything else is taken from the snapshot of the last look. One small request
     * when nothing changed. Falls back to FULL when there is no snapshot yet or the feed
     * cannot be trusted.
     */
    QUICK,
}

/**
 * The change feed: every device keeps one small journal file on the NAS
 * (`<sync folder>/.note-sync/<device id>.json`) naming the paths it changed there. The NAS
 * cannot push, so this is the next best thing: other devices learn what changed from one
 * folder listing instead of walking every folder.
 *
 * The format is shared with the iPad app (plain JSON, integers and strings only).
 */
@Serializable
data class ChangeJournal(
    val format: Int = 1,
    val device: String,
    val name: String,
    /** Sequence number of the newest change. */
    val seq: Int = 0,
    /**
     * Every change numbered `first` or later is still listed (an older entry of a path may
     * have been replaced by a newer one). A reader that last saw a number below `first - 1`
     * missed something and must look at everything.
     */
    val first: Int = 1,
    val entries: List<Entry> = emptyList(),
    /** Filler that makes consecutive versions of the file differ in size. */
    val pad: String? = null,
) {
    /** `s`: sequence number; `p`: path relative to the sync folder. */
    @Serializable
    data class Entry(val s: Int, val p: String)

    val fileName: String get() = "$device.json"

    fun record(path: String): ChangeJournal {
        val next = seq + 1
        var list = entries.filter { it.p != path } + Entry(next, path)
        var reach = first
        if (list.size > MAX_ENTRIES) {
            val dropped = list.size - MAX_ENTRIES
            reach = list[dropped - 1].s + 1
            list = list.drop(dropped)
        }
        return copy(seq = next, first = reach, entries = list)
    }

    /** Paths changed after `cursor`; null when the journal no longer reaches back that far. */
    fun changesAfter(cursor: Int): List<String>? {
        if (seq < cursor || first > cursor + 1) return null
        return entries.filter { it.s > cursor }.map { it.p }
    }

    companion object {
        const val FOLDER_NAME = ".note-sync"
        const val MAX_ENTRIES = 1000
    }
}

/** How far a device has read another device's journal (`sig`: the file's signature then). */
@Serializable
data class FeedCursor(val sig: String, val seq: Int)

/** What the NAS held at a path the last time this device looked (`m`: epoch milliseconds). */
@Serializable
data class RemoteStamp(val d: Boolean, val s: Long = 0, val m: Long? = null, val e: String? = null) {
    fun item(path: String) = RemoteItem(path, d, s, m?.let { Instant.ofEpochMilli(it) }, e)

    companion object {
        fun of(item: RemoteItem) = RemoteStamp(item.isDirectory, item.size, item.modified?.toEpochMilli(), item.etag)
    }
}
