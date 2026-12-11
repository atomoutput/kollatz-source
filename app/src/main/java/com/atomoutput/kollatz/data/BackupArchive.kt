package com.atomoutput.kollatz.data

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** One directory of saved JSON, and the name it travels under inside an archive. */
data class BackupSection(val folder: String, val dir: File)

/** Counts from writing or reading a backup archive. */
data class BackupResult(
    val restored: Map<String, Int> = emptyMap(),
    val skipped: Int = 0,
    val repaired: Int = 0,
    /** True when the archive was refused whole, in which case nothing was written. */
    val aborted: Boolean = false
) {
    fun count(folder: String): Int = restored[folder] ?: 0
    val total: Int get() = restored.values.sum()
}

/**
 * Reading and writing the backup archive.
 *
 * Two things were wrong with it. Drum kits were never written, so a backup taken before
 * a reinstall came back without them and the user found out afterwards — the one moment
 * where being told what a backup contains matters. And the restore wrote each entry as it
 * read it, so an archive that was truncated, hostile or simply ran into a limit part-way
 * through left the app holding half of one backup and half of another, with no way to
 * tell which files came from where.
 *
 * The restore now reads and validates the whole archive before writing anything. What
 * gets written is the normalized form of each entry, through an atomic per-file write, so
 * the failure that remains is the narrow one where the process dies between two
 * completed files rather than the wide one where any failure at all interleaves two
 * backups.
 *
 * Kept separate from [PresetRepository] because it needs no Android context: it takes the
 * directories and a normalizer, which is what lets the whole path be tested against real
 * archives.
 */
object BackupArchive {

    /**
     * Writes every JSON file in each section into [output].
     *
     * @return how many files were written per section folder.
     */
    fun export(output: OutputStream, sections: List<BackupSection>): BackupResult {
        val counts = mutableMapOf<String, Int>()
        ZipOutputStream(output).use { zip ->
            for (section in sections) {
                var written = 0
                section.dir.listFiles()?.filter { it.extension == "json" }?.sortedBy { it.name }?.forEach { file ->
                    zip.putNextEntry(ZipEntry("${section.folder}/${file.name}"))
                    file.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                    written++
                }
                counts[section.folder] = written
            }
        }
        return BackupResult(restored = counts)
    }

    /**
     * Reads [input] whole, then writes what it contained.
     *
     * @param normalize turns one entry's text into what should be stored, or null if it
     *   cannot be read at all. The second element reports whether values had to be
     *   corrected, so the caller can say so.
     */
    fun restore(
        input: InputStream,
        sections: List<BackupSection>,
        normalize: (folder: String, text: String) -> Pair<String, Boolean>?
    ): BackupResult {
        val byFolder = sections.associateBy { it.folder }
        // Staged first, written second: an archive that runs out part-way through must
        // not leave half of it applied over the current library.
        val staged = mutableListOf<Triple<File, String, String>>()   // dir, filename, text
        val counts = mutableMapOf<String, Int>()
        var skipped = 0
        var repaired = 0
        var entriesSeen = 0
        var totalBytes = 0L

        ZipInputStream(input).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (++entriesSeen > ImportLimits.MAX_ZIP_ENTRIES || totalBytes > ImportLimits.MAX_ZIP_TOTAL_BYTES) {
                    // Past the limits, the archive is not a backup this app wrote. Refusing
                    // it whole is the only answer that leaves the library in a state
                    // somebody can reason about — a partial restore is half of one backup
                    // over half of another, with nothing to say which is which. The limits
                    // sit far above any real library so that this is never a judgement
                    // call about somebody's actual presets.
                    return BackupResult(skipped = entriesSeen, aborted = true)
                }
                val name = entry.name
                val folder = name.substringBefore('/', "")
                val section = byFolder[folder]
                val filename = name.substringAfter('/', "")
                if (section != null && name.endsWith(".json") && isPlainFilename(filename)) {
                    val text = ImportLimits.readTextOrNull(zip)
                    if (text == null) {
                        skipped++
                    } else {
                        totalBytes += text.length
                        val normalized = normalize(folder, text)
                        if (normalized == null) {
                            skipped++
                        } else {
                            if (normalized.second) repaired++
                            staged.add(Triple(section.dir, filename, normalized.first))
                            counts[folder] = (counts[folder] ?: 0) + 1
                        }
                    }
                } else if (name.isNotEmpty() && !entry.isDirectory) {
                    skipped++
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }

        for ((dir, filename, text) in staged) {
            dir.mkdirs()
            ImportLimits.writeTextAtomic(File(dir, filename), text)
        }
        return BackupResult(counts, skipped, repaired)
    }

    /**
     * True for a name that can only land inside the directory it was given.
     *
     * An archive names its own destinations, and `../` in an entry name is the oldest
     * trick there is. A leading dot is refused too: not an escape, but every listing in
     * the app hides such a file, so it would restore into something invisible.
     */
    private fun isPlainFilename(name: String): Boolean =
        name.isNotEmpty() &&
            !name.contains('/') &&
            !name.contains('\\') &&
            !name.startsWith(".") &&
            name != ".."
}
