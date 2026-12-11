package com.atomoutput.kollatz.data

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * What an import produced: which kind of item it was, the name and file it was stored under,
 * or why it was refused.
 *
 * [repairs] is how many values had to be brought into range — a file can be accepted and
 * still deserve a word about it, which is the difference between "imported" and "imported
 * silently mangled". [renamedFrom] is the name the file carried when the library already had
 * an item of that name, which an import never replaces; [alreadyThere] says the library held
 * this very item already, so nothing was written and [filename] is the one it is in.
 */
data class ImportResult(
    val kind: LibraryKind? = null,
    val name: String? = null,
    val filename: String? = null,
    val renamedFrom: String? = null,
    val alreadyThere: Boolean = false,
    val repairs: Int = 0,
    val details: List<String> = emptyList(),
    val error: String? = null
)

/**
 * JSON file-based preset storage.
 * Saves/loads GlitchPatch as JSON files in context.filesDir/presets/.
 *
 * Every path that reads a file — including the app's own preset directory, which a user
 * can edit and a restore can overwrite — passes what it decodes through
 * [PatchValidation] before returning it. Deserialization proves types and nothing more,
 * and the playback loop indexes and divides by values that come straight out of these
 * files. See that class for what happens without it.
 */
class PresetRepository(context: Context) {

    companion object {
        const val FOLDER_PRESETS = "presets"
        const val FOLDER_SOUNDS = "sounds"
        const val FOLDER_KITS = "kits"

        /** How much of a file is read for its name. */
        private const val HEAD_BYTES = 4096
        private val NAME_FIELD = Regex(""""name"\s*:\s*"((?:[^"\\]|\\.)*)"""")

        /** 2026-01-01: when the factory patterns say they were saved, below anything of the user's. */
        private const val FACTORY_DATE = 1_767_225_600_000L
    }


    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val presetsDir: File = File(context.filesDir, "presets").also { it.mkdirs() }
    private val soundsDir: File = File(context.filesDir, "sounds").also { it.mkdirs() }
    private val kitsDir: File = File(context.filesDir, "kits").also { it.mkdirs() }

    private fun dirFor(kind: LibraryKind): File = when (kind) {
        LibraryKind.PRESET -> presetsDir
        LibraryKind.SOUND -> soundsDir
        LibraryKind.KIT -> kitsDir
    }

    /**
     * The name the item in [file] holds: read from its head, or from the whole file when the
     * head does not say. Null when the file cannot be read as an item at all.
     */
    private fun nameOf(file: File): String? = try {
        nameFromHead(file) ?: file.inputStream().use { ImportLimits.readTextOrNull(it) }
            ?.let { ((json.parseToJsonElement(it) as? JsonObject)?.get("name") as? JsonPrimitive) }
            ?.takeIf { it.isString }?.content
    } catch (e: Exception) {
        null
    }

    /** Writes [text] as the item called [name] in [dir]; see [LibraryFiles.fileFor]. */
    private fun store(dir: File, name: String, text: String): String {
        val file = LibraryFiles.fileFor(dir, name, ::nameOf)
        ImportLimits.writeTextAtomic(file, text)
        return file.name
    }

    suspend fun savePreset(patch: GlitchPatch): String = withContext(Dispatchers.IO) {
        store(presetsDir, patch.name, json.encodeToString(patch))
    }

    suspend fun loadPreset(filename: String): GlitchPatch? = withContext(Dispatchers.IO) {
        val file = File(presetsDir, filename)
        if (!file.exists()) return@withContext null
        try {
            val text = file.inputStream().use { ImportLimits.readTextOrNull(it) }
                ?: return@withContext null.also {
                    Log.e("PresetRepository", "Preset exceeds the size limit: $filename")
                }
            val validated = PatchValidation.validate(json.decodeFromString<GlitchPatch>(text))
            if (!validated.isClean) {
                Log.w("PresetRepository", "Repaired ${validated.repairCount} values in $filename: ${validated.repairs}")
            }
            validated.value
        } catch (e: Exception) {
            Log.e("PresetRepository", "Failed to load preset: $filename", e)
            null
        }
    }

    fun listPresets(): List<PresetInfo> {
        return presetsDir.listFiles()
            ?.filter { it.extension == "json" }
            ?.map { file ->
                try {
                    // The name is the file's first field: read it from the head rather than
                    // decoding a whole project (a third of a megabyte) to list it.
                    val name = nameFromHead(file) ?: json.decodeFromString<GlitchPatch>(
                        file.inputStream().use { ImportLimits.readTextOrNull(it) }
                            ?: error("preset file exceeds the size limit")
                    ).name
                    PresetInfo(
                        filename = file.name,
                        name = name,
                        timestamp = file.lastModified()
                    )
                } catch (e: Exception) {
                    Log.w("PresetRepository", "Failed to parse preset metadata: ${file.name}", e)
                    PresetInfo(
                        filename = file.name,
                        name = file.nameWithoutExtension,
                        timestamp = file.lastModified()
                    )
                }
            }
            ?.sortedByDescending { it.timestamp }
            ?: emptyList()
    }

    /**
     * The "name" a preset or kit file starts with, read from its first few kilobytes; null when it
     * is not there (an older layout, an edited file), and the caller decodes the whole file.
     */
    private fun nameFromHead(file: File): String? {
        val head = file.inputStream().use { input ->
            val buffer = ByteArray(HEAD_BYTES)
            val read = input.read(buffer)
            if (read <= 0) return null
            String(buffer, 0, read, Charsets.UTF_8)
        }
        val match = NAME_FIELD.find(head) ?: return null
        // The first field, not a "name" deeper in: only whitespace and "{" may come before it.
        if (head.substring(0, match.range.first).any { !it.isWhitespace() && it != '{' }) return null
        return try { json.decodeFromString<String>("\"" + match.groupValues[1] + "\"") } catch (e: Exception) { null }
    }

    /**
     * Writes the factory patterns and kits (see [FactoryContent]) where no file of the same name
     * exists, so nothing the user saved is replaced. They are dated in the past, in their own
     * order, so they list below anything the user has saved. Returns how many were written.
     */
    suspend fun seedFactory(presets: List<GlitchPatch>, kits: List<DrumKit>): Int = withContext(Dispatchers.IO) {
        var written = 0
        fun put(dir: File, name: String, text: () -> String, index: Int) {
            val file = File(dir, LibraryFiles.safeFilename(name))
            if (file.exists()) return
            try {
                ImportLimits.writeTextAtomic(file, text())
                file.setLastModified(FACTORY_DATE - index * 60_000L)
                written++
            } catch (e: Exception) {
                Log.w("PresetRepository", "Could not write factory item: $name", e)
            }
        }
        presets.forEachIndexed { i, p -> put(presetsDir, p.name, { json.encodeToString(p) }, i) }
        kits.forEachIndexed { i, k -> put(kitsDir, k.name, { json.encodeToString(k) }, i) }
        written
    }

    suspend fun deletePreset(filename: String): Boolean = withContext(Dispatchers.IO) {
        File(presetsDir, filename).delete()
    }

    // ==================== SOUND PRESETS ====================

    suspend fun saveSound(sound: TrackSound): String = withContext(Dispatchers.IO) {
        store(soundsDir, sound.name, json.encodeToString(sound))
    }

    suspend fun loadSound(filename: String): TrackSound? = withContext(Dispatchers.IO) {
        val file = File(soundsDir, filename)
        if (!file.exists()) return@withContext null
        try {
            val text = file.inputStream().use { ImportLimits.readTextOrNull(it) } ?: return@withContext null
            PatchValidation.validate(json.decodeFromString<TrackSound>(text)).value
        } catch (e: Exception) {
            Log.e("PresetRepository", "Failed to load sound: $filename", e)
            null
        }
    }

    fun listSounds(): List<PresetInfo> {
        return soundsDir.listFiles()
            ?.filter { it.extension == "json" }
            ?.map { file ->
                try {
                    val sound = json.decodeFromString<TrackSound>(
                        file.inputStream().use { ImportLimits.readTextOrNull(it) }
                            ?: error("sound file exceeds the size limit")
                    )
                    PresetInfo(filename = file.name, name = sound.name, timestamp = file.lastModified())
                } catch (e: Exception) {
                    Log.w("PresetRepository", "Failed to parse sound metadata: ${file.name}", e)
                    PresetInfo(filename = file.name, name = file.nameWithoutExtension, timestamp = file.lastModified())
                }
            }
            ?.sortedByDescending { it.timestamp }
            ?: emptyList()
    }

    suspend fun deleteSound(filename: String): Boolean = withContext(Dispatchers.IO) {
        File(soundsDir, filename).delete()
    }

    // ==================== BACKUP / RESTORE ====================

    /** Everything the app has saved, in the order a restore reads it back. */
    private val backupSections: List<BackupSection>
        get() = listOf(
            BackupSection(FOLDER_PRESETS, presetsDir),
            BackupSection(FOLDER_SOUNDS, soundsDir),
            // Kits were missing from the archive entirely, so a backup taken before a
            // reinstall came back without them.
            BackupSection(FOLDER_KITS, kitsDir)
        )

    suspend fun exportBackupZip(outputStream: OutputStream): BackupResult = withContext(Dispatchers.IO) {
        BackupArchive.export(outputStream, backupSections)
    }

    /**
     * Restore a backup, merging with what is already saved.
     *
     * The whole archive is read and validated before anything is written — a truncated or
     * oversized archive used to leave half of one backup applied over the library — and
     * each entry is stored in its normalized form, so a file is repaired once here rather
     * than on every load afterwards. An entry that will not decode is skipped and counted
     * rather than failing the restore, since a backup is usually being restored precisely
     * because something else went wrong.
     */
    suspend fun importBackupZip(inputStream: InputStream): BackupResult = withContext(Dispatchers.IO) {
        BackupArchive.restore(inputStream, backupSections) { folder, text ->
            try {
                when (folder) {
                    FOLDER_PRESETS -> PatchValidation.validate(json.decodeFromString<GlitchPatch>(text))
                        .let { json.encodeToString(it.value) to !it.isClean }
                    FOLDER_SOUNDS -> PatchValidation.validate(json.decodeFromString<TrackSound>(text))
                        .let { json.encodeToString(it.value) to !it.isClean }
                    FOLDER_KITS -> PatchValidation.validate(json.decodeFromString<DrumKit>(text))
                        .let { json.encodeToString(it.value) to !it.isClean }
                    else -> null
                }
            } catch (e: Exception) {
                Log.w("PresetRepository", "Skipping unreadable entry in backup: $folder", e)
                null
            }
        }
    }

    // ==================== SINGLE FILE EXPORT / IMPORT ====================

    /**
     * What [filename] in [kind]'s list holds, to be written out as it is; null when the file is
     * no longer there. Read whole before anything is opened to write to, so an export of a row
     * deleted meanwhile fails without touching the place it was going to.
     */
    suspend fun readForExport(kind: LibraryKind, filename: String): ByteArray? = withContext(Dispatchers.IO) {
        val file = File(dirFor(kind), filename)
        if (!file.isFile) null else file.readBytes()
    }

    /**
     * Imports one preset, sound or kit from [inputStream] into its own list, whichever it is.
     *
     * The kind is read from the file's shape ([LibraryFiles.kindOf]) rather than from which key
     * was pressed: decoding alone accepted a sound, or any JSON at all, as an empty preset. An
     * import never replaces anything. An item of the same name that is this very item is left
     * as it is; one that differs keeps its name, and the import takes the next free one.
     */
    suspend fun importFromStream(inputStream: InputStream): ImportResult = withContext(Dispatchers.IO) {
        val text = ImportLimits.readTextOrNull(inputStream)
            ?: return@withContext ImportResult(error = "the file is too large to be a preset, sound or kit")
        val element = try {
            json.parseToJsonElement(text)
        } catch (e: Exception) {
            null
        }
        val kind = element?.let(LibraryFiles::kindOf)
        if (element == null || kind == null) return@withContext ImportResult(error = "not a preset, sound or kit")
        try {
            when (kind) {
                LibraryKind.PRESET -> keep(kind, PatchValidation.validate(decode<GlitchPatch>(element)),
                    { it.name }, { p, n -> p.copy(name = n) }, ::loadPreset) { json.encodeToString(it) }
                LibraryKind.SOUND -> keep(kind, PatchValidation.validate(decode<TrackSound>(element)),
                    { it.name }, { s, n -> s.copy(name = n) }, ::loadSound) { json.encodeToString(it) }
                LibraryKind.KIT -> keep(kind, PatchValidation.validate(decode<DrumKit>(element)),
                    { it.name }, { k, n -> k.copy(name = n) }, ::loadKit) { json.encodeToString(it) }
            }
        } catch (e: Damaged) {
            Log.w("PresetRepository", "Refused a damaged ${kind.noun} file", e.cause)
            ImportResult(kind = kind, error = "the ${kind.noun} in it is damaged")
        }
    }

    /** A file of the right shape whose values do not decode. */
    private class Damaged(cause: Throwable) : Exception(cause)

    private inline fun <reified T> decode(element: JsonElement): T = try {
        json.decodeFromJsonElement<T>(element)
    } catch (e: SerializationException) {
        throw Damaged(e)
    } catch (e: IllegalArgumentException) {
        throw Damaged(e)
    }

    /**
     * Stores an imported item in [kind]'s list without replacing anything there.
     *
     * The normalized form is stored, not the bytes that arrived, so a file is repaired once on
     * the way in rather than on every load that follows.
     */
    private suspend fun <T> keep(
        kind: LibraryKind,
        validated: Validated<T>,
        nameIn: (T) -> String,
        renamed: (T, String) -> T,
        load: suspend (String) -> T?,
        encode: (T) -> String
    ): ImportResult {
        val dir = dirFor(kind)
        val incoming = validated.value
        val wanted = nameIn(incoming).trim().ifEmpty { "imported ${kind.noun}" }
        val names = dir.listFiles()?.filter { it.extension == "json" }?.sortedBy { it.name }
            ?.associate { it.name to nameOf(it) }.orEmpty()
        // Importing a file twice, or one exported from this library, leaves one copy.
        names.entries.firstOrNull { it.value == wanted }?.key?.let { same ->
            val held = load(same)
            if (held != null && renamed(held, wanted) == renamed(incoming, wanted)) {
                return ImportResult(kind = kind, name = wanted, filename = same, alreadyThere = true)
            }
        }
        val name = LibraryFiles.uniqueName(wanted, names.values.filterNotNull())
        val item = if (name == nameIn(incoming)) incoming else renamed(incoming, name)
        val filename = store(dir, name, encode(item))
        return ImportResult(
            kind = kind, name = name, filename = filename,
            renamedFrom = wanted.takeIf { name != wanted },
            repairs = validated.repairCount, details = validated.repairs
        )
    }

    // ==================== DRUM KIT PRESETS ====================

    suspend fun saveKit(kit: DrumKit): String = withContext(Dispatchers.IO) {
        store(kitsDir, kit.name, json.encodeToString(kit))
    }

    suspend fun loadKit(filename: String): DrumKit? = withContext(Dispatchers.IO) {
        val file = File(kitsDir, filename)
        if (!file.exists()) return@withContext null
        try {
            val text = file.inputStream().use { ImportLimits.readTextOrNull(it) } ?: return@withContext null
            PatchValidation.validate(json.decodeFromString<DrumKit>(text)).value
        } catch (e: Exception) {
            Log.e("PresetRepository", "Failed to load kit: $filename", e)
            null
        }
    }

    fun listKits(): List<KitInfo> {
        return kitsDir.listFiles()
            ?.filter { it.extension == "json" }
            ?.map { file ->
                try {
                    val name = nameFromHead(file) ?: json.decodeFromString<DrumKit>(
                        file.inputStream().use { ImportLimits.readTextOrNull(it) }
                            ?: error("kit file exceeds the size limit")
                    ).name
                    KitInfo(
                        filename = file.name,
                        name = name,
                        timestamp = file.lastModified()
                    )
                } catch (e: Exception) {
                    Log.w("PresetRepository", "Failed to parse kit metadata: ${file.name}", e)
                    KitInfo(
                        filename = file.name,
                        name = file.nameWithoutExtension,
                        timestamp = file.lastModified()
                    )
                }
            }
            ?.sortedByDescending { it.timestamp }
            ?: emptyList()
    }

    suspend fun deleteKit(filename: String): Boolean = withContext(Dispatchers.IO) {
        File(kitsDir, filename).delete()
    }

    /**
     * An item as the library writes it, for exporting what is open without saving it first.
     *
     * Here rather than at the caller so that each kind of file is written one way. A caller
     * once built its own serializer, which encoded under different rules and produced a kit
     * file only half-agreeing with the ones the library holds.
     */
    fun encode(patch: GlitchPatch): String = json.encodeToString(patch)

    fun encode(sound: TrackSound): String = json.encodeToString(sound)

    fun encode(kit: DrumKit): String = json.encodeToString(kit)
}
