package com.atomoutput.kollatz.data

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream

/**
 * Size limits for anything the app reads from outside itself.
 *
 * Imports used to be read with `readText()` and `readBytes()`, which are as large as
 * whatever they are handed. A preset is a few tens of kilobytes; a backup archive is a
 * few hundred. Nothing legitimate approaches these ceilings, and a compressed archive can
 * expand to far more than its own size on disk, so the read has to stop somewhere it
 * chooses rather than where the file ends.
 */
object ImportLimits {

    /** One preset, sound or kit. Two orders of magnitude above a real one. */
    const val MAX_JSON_BYTES = 2 * 1024 * 1024

    /**
     * Entries in a backup archive before it is treated as hostile rather than large.
     *
     * Far above any real library, because passing it refuses the archive outright: the
     * limit must never be a judgement about somebody's actual presets.
     */
    const val MAX_ZIP_ENTRIES = 4096

    /** Total decompressed bytes accepted from one archive. */
    const val MAX_ZIP_TOTAL_BYTES = 64L * 1024 * 1024

    /**
     * Reads UTF-8 text, giving up at [maxBytes].
     *
     * Returns null when the source is larger, rather than a truncated string that would
     * then fail to parse for a misleading reason.
     */
    fun readTextOrNull(input: InputStream, maxBytes: Int = MAX_JSON_BYTES): String? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxBytes) return null
            out.write(buffer, 0, read)
        }
        return out.toByteArray().decodeToString()
    }

    /**
     * Writes [text] so that the file is either its old contents or its new ones.
     *
     * `writeText` truncates in place: a crash, a full disk or a process kill between the
     * truncate and the write leaves an empty or half-written preset where the user's work
     * used to be.
     */
    fun writeTextAtomic(file: File, text: String) {
        val tmp = File(file.parentFile, "${file.name}.tmp")
        try {
            tmp.writeText(text)
            if (!tmp.renameTo(file)) {
                // Rename can fail if the destination exists on some filesystems.
                file.delete()
                if (!tmp.renameTo(file)) {
                    file.writeText(text)
                }
            }
        } catch (e: java.io.IOException) {
            throw StorageWriteException(e)
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }
}

/**
 * The app could not write to its own storage: a full disk, nearly always.
 *
 * Its own type so that a message can say so. An import or a restore fails with an
 * IOException either way, and "the file could not be read" is the wrong thing to tell
 * somebody whose phone is full.
 */
class StorageWriteException(cause: java.io.IOException) : java.io.IOException("could not write to the app's storage", cause)
