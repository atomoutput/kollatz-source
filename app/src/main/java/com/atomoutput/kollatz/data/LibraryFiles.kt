package com.atomoutput.kollatz.data

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.text.Normalizer

/** The three things the library keeps, each in a folder of its own. */
enum class LibraryKind(val folder: String, val noun: String) {
    PRESET(PresetRepository.FOLDER_PRESETS, "preset"),
    SOUND(PresetRepository.FOLDER_SOUNDS, "sound"),
    KIT(PresetRepository.FOLDER_KITS, "kit")
}

/**
 * Naming the library's files, and telling its three kinds of file apart.
 *
 * Kept apart from [PresetRepository] because none of it needs an Android context, so it is
 * tested against real directories and real file shapes.
 */
object LibraryFiles {

    /** Everything but letters, marks and digits of any script, `_`, `-` and the space. */
    private val UNSAFE = Regex("[^\\p{L}\\p{M}\\p{N}_\\- ]")

    /** A sound's own fields, in every version that wrote one. */
    private val SOUND_FIELDS = setOf("genericLfos", "internal", "layer1", "layer2", "lfo1", "lfo2")

    /**
     * A filename for [name] that cannot escape its directory or land on a hidden file.
     *
     * Stripping the separators is what stops `../../` from leaving the directory; the
     * fallback is what stops a name of nothing but punctuation from producing `.json`, which
     * every listing then hides. Letters of every script are kept: keeping only A to Z turned
     * every name written in Cyrillic, Greek or Japanese into "Untitled", so each such save
     * erased the one before it.
     */
    fun safeFilename(name: String): String {
        val stripped = Normalizer.normalize(name, Normalizer.Form.NFC).replace(UNSAFE, "").trim().take(50)
            // Never half of a character from outside the basic plane.
            .let { if (it.isNotEmpty() && it.last().isHighSurrogate()) it.dropLast(1) else it }
        return if (stripped.isEmpty()) "Untitled.json" else "$stripped.json"
    }

    /**
     * The file [name] is saved to in [dir]: the one already holding an item of that name, which
     * a save replaces (the name dialog has said so, case aside), or else a file nothing else
     * uses.
     *
     * Names that clean to the same filename — "Kick!" and "Kick", or two names the cleaning
     * used to empty — shared one file, and the second save erased the first without a word.
     * [nameOf] reads the name a file holds; null when it cannot be read.
     */
    fun fileFor(dir: File, name: String, nameOf: (File) -> String?): File {
        val files = dir.listFiles()?.filter { it.extension == "json" }?.sortedBy { it.name }.orEmpty()
        val names = files.associateWith(nameOf)
        (names.entries.firstOrNull { it.value == name } ?: names.entries.firstOrNull { it.value.equals(name, ignoreCase = true) })
            ?.let { return it.key }
        val base = safeFilename(name).removeSuffix(".json")
        val taken = files.map { it.name.lowercase() }.toSet()
        var n = 1
        while (true) {
            val candidate = if (n == 1) "$base.json" else "$base $n.json"
            if (candidate.lowercase() !in taken) return File(dir, candidate)
            n++
        }
    }

    /** [name], or "[name] 2", "[name] 3" and so on: the first that is not in [taken], case aside. */
    fun uniqueName(name: String, taken: Collection<String>): String {
        val used = taken.map { it.lowercase() }.toSet()
        if (name.lowercase() !in used) return name
        var n = 2
        while ("$name $n".lowercase() in used) n++
        return "$name $n"
    }

    /**
     * Which of the library's kinds [element] is, read from its shape; null for anything else.
     *
     * Decoding cannot tell them apart. Every field of a preset has a default and unknown keys
     * are ignored, so that files from other versions still load, and that let a sound, an
     * empty `{}` or any JSON at all decode as an empty preset, which then replaced a preset of
     * the same name. So the kind is read from what only that kind has had, in every version
     * that wrote one:
     * - a preset's tracks each carry an `id`;
     * - a kit's tracks are sounds, each with a `name` and no `id`;
     * - a sound has no tracks, has a `name`, and has at least one of a sound's own fields.
     */
    fun kindOf(element: JsonElement): LibraryKind? {
        val obj = element as? JsonObject ?: return null
        val tracks = obj["tracks"]
        if (tracks != null) {
            if (tracks !is JsonArray) return null
            val first = tracks.firstOrNull()
            if (first != null && first !is JsonObject) return null
            return when {
                first is JsonObject && "id" in first -> LibraryKind.PRESET
                first is JsonObject && first.hasString("name") && obj.hasString("name") -> LibraryKind.KIT
                // No tracks to go by: a preset always states its tempo, a kit its voices.
                first == null && "bpm" in obj -> LibraryKind.PRESET
                first == null && obj.hasString("name") && "internalParts" in obj -> LibraryKind.KIT
                else -> null
            }
        }
        return if (obj.hasString("name") && "bpm" !in obj && SOUND_FIELDS.any { it in obj }) LibraryKind.SOUND else null
    }

    private fun JsonObject.hasString(key: String): Boolean = (this[key] as? JsonPrimitive)?.isString == true
}
