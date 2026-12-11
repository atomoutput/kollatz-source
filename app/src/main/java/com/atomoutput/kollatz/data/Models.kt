package com.atomoutput.kollatz.data

import androidx.compose.runtime.Stable
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.math.roundToInt

// =====================================================================
// Enums for IDM sequencer features
// =====================================================================

/**
 * @param multiplier length of one step in quarter notes. Approximate for triplets.
 * @param subUnits exact steps advanced per sixteenth-note base tick, in units of
 *   [StepClock.UNITS_PER_STEP]. Every supported division is a whole number of 48ths,
 *   so positions accumulated from this never drift — unlike [multiplier], where the
 *   triplets are rounded decimals (0.1667 is not one sixth) and compound over a set.
 *   Use this for scheduling and [multiplier] only for durations.
 */
@Serializable
enum class ClockDivision(
    val label: String,
    val multiplier: Float,
    val group: String,
    val subUnits: Int
) {
    WHOLE("1/1", 4.0f, "straight", 3),
    HALF("1/2", 2.0f, "straight", 6),
    QUARTER("1/4", 1.0f, "straight", 12),
    EIGHTH("1/8", 0.5f, "straight", 24),
    SIXTEENTH("1/16", 0.25f, "straight", 48),
    THIRTY_SECOND("1/32", 0.125f, "straight", 96),
    HALF_DOT("1/2.", 3.0f, "dotted", 4),
    QUARTER_DOT("1/4.", 1.5f, "dotted", 8),
    EIGHTH_DOT("1/8.", 0.75f, "dotted", 16),
    SIXTEENTH_DOT("1/16.", 0.375f, "dotted", 32),
    THIRTY_SECOND_DOT("1/32.", 0.1875f, "dotted", 64),
    QUARTER_TRIPLET("1/4T", 0.6667f, "triplet", 18),
    EIGHTH_TRIPLET("1/8T", 0.3333f, "triplet", 36),
    SIXTEENTH_TRIPLET("1/16T", 0.1667f, "triplet", 72),
    THIRTY_SECOND_TRIPLET("1/32T", 0.0833f, "triplet", 144);

    /** Exact step duration in nanoseconds given a sixteenth-note [baseStepNs]. */
    fun stepNs(baseStepNs: Long): Long = baseStepNs * UNITS_PER_STEP / subUnits

    companion object {
        /**
         * Position units per sequencer step. 48 is the LCM of every division's
         * denominator, which is what lets [subUnits] be a whole number for all of them.
         */
        const val UNITS_PER_STEP = 48

        val entries_list = entries.toList()
        val straight = entries.filter { it.group == "straight" }
        val dotted = entries.filter { it.group == "dotted" }
        val triplet = entries.filter { it.group == "triplet" }
    }
}

@Serializable
enum class PlayDirection(val label: String) {
    FORWARD("FWD"),
    REVERSE("REV"),
    PENDULUM("PNDL"),
    RANDOM("RND");

    companion object {
        val entries_list = entries.toList()
    }
}

/**
 * Whether a step plays this pass, on top of its chance.
 *
 * A ratio condition, [a]:[b], plays on the [a]th of every [b] passes of the pattern; every one
 * from 1:2 to 8:8 is here. [PREVIOUS] and [NEIGHBOUR] play on the result of the last condition
 * evaluated on this track, or on the track before it — see [remembered].
 *
 * Serialized by name, so an entry can be added but none renamed or removed.
 */
@Serializable
enum class StepCondition(val label: String, val description: String, val a: Int = 0, val b: Int = 0) {
    ALWAYS("---", "Always triggers"),
    FILL("FIL", "Only when fill is active"),
    NOT_FILL("!FL", "Only when fill is NOT active"),
    FIRST("1st", "First play of pattern only"),
    NOT_FIRST("!1", "Every play except first"),
    EVERY_2("2:2", "Every 2nd play", 2, 2),
    EVERY_3("3:3", "Every 3rd play", 3, 3),
    EVERY_4("4:4", "Every 4th play", 4, 4),
    PLAY_1_OF_2("1:2", "1st of every 2 plays", 1, 2),
    PLAY_2_OF_3("2:3", "2nd of every 3 plays", 2, 3),
    PLAY_1_OF_4("1:4", "1st of every 4 plays", 1, 4),
    PLAY_3_OF_4("3:4", "3rd of every 4 plays", 3, 4),
    PERCENT_50("50%", "50% probability (replaces per-step prob)"),
    PERCENT_25("25%", "25% probability"),
    PERCENT_75("75%", "75% probability"),
    PLAY_1_OF_3("1:3", "1st of every 3 plays", 1, 3),
    PLAY_2_OF_4("2:4", "2nd of every 4 plays", 2, 4),
    PLAY_1_OF_5("1:5", "1st of every 5 plays", 1, 5),
    PLAY_2_OF_5("2:5", "2nd of every 5 plays", 2, 5),
    PLAY_3_OF_5("3:5", "3rd of every 5 plays", 3, 5),
    PLAY_4_OF_5("4:5", "4th of every 5 plays", 4, 5),
    PLAY_5_OF_5("5:5", "5th of every 5 plays", 5, 5),
    PLAY_1_OF_6("1:6", "1st of every 6 plays", 1, 6),
    PLAY_2_OF_6("2:6", "2nd of every 6 plays", 2, 6),
    PLAY_3_OF_6("3:6", "3rd of every 6 plays", 3, 6),
    PLAY_4_OF_6("4:6", "4th of every 6 plays", 4, 6),
    PLAY_5_OF_6("5:6", "5th of every 6 plays", 5, 6),
    PLAY_6_OF_6("6:6", "6th of every 6 plays", 6, 6),
    PLAY_1_OF_7("1:7", "1st of every 7 plays", 1, 7),
    PLAY_2_OF_7("2:7", "2nd of every 7 plays", 2, 7),
    PLAY_3_OF_7("3:7", "3rd of every 7 plays", 3, 7),
    PLAY_4_OF_7("4:7", "4th of every 7 plays", 4, 7),
    PLAY_5_OF_7("5:7", "5th of every 7 plays", 5, 7),
    PLAY_6_OF_7("6:7", "6th of every 7 plays", 6, 7),
    PLAY_7_OF_7("7:7", "7th of every 7 plays", 7, 7),
    PLAY_1_OF_8("1:8", "1st of every 8 plays", 1, 8),
    PLAY_2_OF_8("2:8", "2nd of every 8 plays", 2, 8),
    PLAY_3_OF_8("3:8", "3rd of every 8 plays", 3, 8),
    PLAY_4_OF_8("4:8", "4th of every 8 plays", 4, 8),
    PLAY_5_OF_8("5:8", "5th of every 8 plays", 5, 8),
    PLAY_6_OF_8("6:8", "6th of every 8 plays", 6, 8),
    PLAY_7_OF_8("7:8", "7th of every 8 plays", 7, 8),
    PLAY_8_OF_8("8:8", "8th of every 8 plays", 8, 8),
    PREVIOUS("PRE", "When the last condition on this track came true"),
    NOT_PREVIOUS("!PRE", "When the last condition on this track did not come true"),
    NEIGHBOUR("NEI", "When the last condition on the track before this one came true"),
    NOT_NEIGHBOUR("!NEI", "When the last condition on the track before this one did not come true");

    /** Whether this is an [a]:[b] ratio. */
    val isRatio: Boolean get() = b > 0

    /**
     * Whether evaluating this is what [PREVIOUS] and [NEIGHBOUR] look back at. A step with no
     * condition has nothing to remember, and those two read the record rather than add to it.
     */
    val remembered: Boolean
        get() = this != ALWAYS && this != PREVIOUS && this != NOT_PREVIOUS && this != NEIGHBOUR && this != NOT_NEIGHBOUR

    companion object {
        val entries_list = entries.toList()

        /**
         * The fifteen the app had before every ratio and PRE and NEI were added. What chaos
         * randomization draws from, so a seed keeps giving the pattern it always gave.
         */
        val classic: List<StepCondition> = entries.take(15)

        /** The [a]:[b] ratio, if [a] is from 1 to [b] and [b] from 2 to 8. */
        fun ratio(a: Int, b: Int): StepCondition? = entries.firstOrNull { it.a == a && it.b == b }
    }
}

// =====================================================================
// Randomization settings — controls what RAND touches
// =====================================================================

@Serializable
data class RandSettings(
    val randomizeTriggers: Boolean = true,
    val randomizeVelocity: Boolean = true,
    val randomizeRetrig: Boolean = true,
    val randomizeConditions: Boolean = true,
    val randomizeMicroTiming: Boolean = true,
    val randomizeMotionLocks: Boolean = true,
    val randomizeNotes: Boolean = true,
    val randomizeCCs: Boolean = true
)

// =====================================================================
// Logic Sequencing models
// =====================================================================

@Serializable
enum class LogicOp(val label: String, val symbol: String) {
    AND("AND", "A&B"),
    OR("OR", "A|B"),
    XOR("XOR", "A^B"),
    NAND("NAND", "!&"),
    A_NOT_B("A-B", "A\\B"),
    B_NOT_A("B-A", "B\\A")
}

@Serializable
data class LogicSettings(
    val enabled: Boolean = false,
    val sourceA: Int = 0,      // Track index (dynamic, up to track count)
    val sourceB: Int = 1,      // Track index (dynamic, up to track count)
    val operation: LogicOp = LogicOp.AND
)

// =====================================================================
// Trigger property lanes (skip, accent, gate, slide)
// =====================================================================

@Serializable
enum class TriggerLaneType(val label: String) {
    SKIP("SKP"), ACCENT("ACC"), GATE("GAT"), SLIDE("SLD")
}

@Serializable
data class TriggerLane(
    val type: TriggerLaneType,
    val steps: List<TriggerLaneStep> = List(16) { TriggerLaneStep() },
    val stepCount: Int = 16,
    val clockDivision: ClockDivision = ClockDivision.SIXTEENTH,
    val direction: PlayDirection = PlayDirection.FORWARD,
    val isCollapsed: Boolean = true,
    val isCoupled: Boolean = true  // when true, follows track's stepCount/clockDivision/direction
)

@Serializable
data class TriggerLaneStep(
    val active: Boolean = false,  // for SKIP and ACCENT (dot toggle)
    val value: Int = 64           // for GATE (0-127) and SLIDE (0-127 amount)
)

// =====================================================================
// Generic MIDI mode
// =====================================================================

@Serializable
/**
 * What a project was saved for. Every project is generic since Volca Drum support was removed
 * in November 2026; [GlitchPatch.deviceMode] survives only so that validation can tell a Volca
 * project from an old file and lay its tracks out as the Volca played them (see
 * `PatchValidation`). Nothing else reads it.
 */
enum class DeviceMode { VOLCA_DRUM, GENERIC }

@Serializable
enum class MidiThrottleProfile(val label: String, val intervalNs: Long) {
    FAST("FAST", 100_000L),           // 100µs — BLE MIDI, software synths
    STANDARD("STANDARD", 320_000L),   // 320µs — USB MIDI (default)
    SAFE("SAFE", 500_000L)            // 500µs — Older hardware
}

@Serializable
enum class ScalePreset(val label: String, val intervals: List<Int>) {
    CHROMATIC("Chromatic", listOf(0,1,2,3,4,5,6,7,8,9,10,11)),
    MAJOR("Major", listOf(0,2,4,5,7,9,11)),
    NATURAL_MINOR("Minor", listOf(0,2,3,5,7,8,10)),
    HARMONIC_MINOR("Harm Min", listOf(0,2,3,5,7,8,11)),
    MELODIC_MINOR("Mel Min", listOf(0,2,3,5,7,9,11)),
    DORIAN("Dorian", listOf(0,2,3,5,7,9,10)),
    PHRYGIAN("Phrygian", listOf(0,1,3,5,7,8,10)),
    LYDIAN("Lydian", listOf(0,2,4,6,7,9,11)),
    MIXOLYDIAN("Mixolyd", listOf(0,2,4,5,7,9,10)),
    PENTA_MAJOR("Penta Maj", listOf(0,2,4,7,9)),
    PENTA_MINOR("Penta Min", listOf(0,3,5,7,10)),
    BLUES("Blues", listOf(0,3,5,6,7,10)),
    WHOLE_TONE("Whole Tone", listOf(0,2,4,6,8,10)),
    DIMINISHED("Diminished", listOf(0,1,3,4,6,7,9,10)),
    IN_SEN("In-Sen", listOf(0,1,5,7,10)),
    HUNGARIAN_MINOR("Hung Min", listOf(0,2,3,6,7,8,11))
}

@Stable
@Serializable
data class ScaleConfig(
    val rootNote: Int = 0,
    val scalePreset: ScalePreset = ScalePreset.CHROMATIC,
    val includedSemitones: List<Int> = (0..11).toList(),
    val octaveMin: Int = 3,
    val octaveMax: Int = 5,
    val chaosEnabled: Boolean = false,
    val chaosProbability: Int = 20,
    val noteVariety: Int = 100  // 0=minimalist (1-2 notes), 100=full range
)

@Serializable
data class GenericCCSlider(
    val id: Int,
    val ccNumber: Int = 1,
    val label: String = "CC $ccNumber",
    val value: Int = 64,
    val channel: Int? = null  // null = use track's midiChannel
)

// =====================================================================
// Composition engine models (CMP tab)
// =====================================================================

@Serializable
enum class TrackRole(val label: String) {
    NONE("---"),
    ANCHOR("ANC"),
    COUNTERPOINT("CTP"),
    GHOST("GHO"),
    MODULATOR("MOD")
}

@Serializable
enum class CompositionEngineType(val label: String) {
    NONE("---"),
    TURING("TUR"),
    GHOST("GHO"),
    COUNTERPOINT("CTP"),
    ATTRACTOR("ATC"),
    WALK("WLK")
}

@Serializable
data class TuringParams(
    val registerLength: Int = 16,      // 2-32 steps
    val mutateProbability: Float = 0f, // 0.0 = locked loop, 1.0 = pure random
    val density: Float = 0.5f,         // Euclidean fill ratio 0.0-1.0
    val range: Int = 2                 // octave span 1-4
)

@Serializable
data class GhostParams(
    val speedMultiplier: Float = 1f,   // 0.5, 0.75, 1.0, 1.333, 1.5, 2.0
    val phaseShift: Float = 0f,        // fractional step offset 0.0-1.0
    val transpose: Int = 0,            // semitones -48 to +48
    val invert: Boolean = false,       // mirror notes around midpoint
    val velocityVariation: Float = 0f, // 0 = copy source, 1 = full random variation
    val gateVariation: Float = 0f      // 0 = copy source, 1 = full random variation
)

@Serializable
enum class CounterpointMotion(val label: String) {
    CONTRARY("Contrary"),   // If source goes up, output goes down
    OBLIQUE("Oblique"),     // Output holds pedal tone, moves only on large leaps
    PARALLEL("Parallel")    // Follows source at fixed interval
}

@Serializable
enum class ParallelInterval(val label: String, val semitones: Int) {
    THIRD("3rds", 3),
    FOURTH("4ths", 5),
    FIFTH("5ths", 7),
    SIXTH("6ths", 9),
    OCTAVE("Oct", 12)
}

@Serializable
data class CounterpointParams(
    val motion: CounterpointMotion = CounterpointMotion.CONTRARY,
    val parallelInterval: ParallelInterval = ParallelInterval.THIRD,
    val repulsion: Int = 3,            // Minimum semitone distance from source (0-12)
    val hocketing: Float = 0f,         // 0.0 = play when source plays, 1.0 = only in gaps
    val hocketPhrase: Int = 0,         // 0 = per-step (legacy), 1-8 = phrase-length hocketing
    val motionThreshold: Int = 4,      // Oblique: semitone leap threshold to trigger movement
    val motionShiftAmount: Int = 2     // Oblique: scale degrees to shift when triggered
)

@Serializable
enum class AttractorShape(val label: String) {
    LORENZ("Lorenz"),
    ROSSLER("Rössler")
}

@Serializable
enum class ZAxisMapping(val label: String) {
    VELOCITY("Vel"),
    GATE("Gate"),
    DENSITY("Dens")
}

@Serializable
data class AttractorParams(
    val shape: AttractorShape = AttractorShape.LORENZ,
    val orbitSpeed: Float = 0.5f,      // 0.0 = slow crawl, 1.0 = fast orbit
    val chaos: Float = 0.5f,           // 0.0 = tight loops, 1.0 = wide chaotic swings
    val zAxisMap: ZAxisMapping = ZAxisMapping.VELOCITY,
    val range: Int = 2                 // octave span 1-4
)

@Serializable
enum class ModulatorTarget(val label: String) {
    MUTATION("Mutate"),       // Target track's Turing mutateProbability
    DENSITY("Density"),       // Target track's Turing density
    SPEED("Speed"),           // Target track's Ghost speedMultiplier
    HOCKETING("Hocket"),      // Target track's Counterpoint hocketing
    REPULSION("Repuls"),      // Target track's Counterpoint repulsion
    GENERIC_CC("CC")          // Target track's generic CC slider
}

@Serializable
data class ModulatorRouting(
    val targetTrackIndex: Int = -1,
    val targetParam: ModulatorTarget = ModulatorTarget.MUTATION,
    val depth: Float = 0.5f,           // 0.0 = no effect, 1.0 = full range modulation
    val targetCCSliderId: Int = 0      // Which CC slider to modulate (when targetParam = GENERIC_CC)
)

// =====================================================================
// Conditional Logic models (macro-arrangement automation)
// =====================================================================

@Serializable
enum class ConditionTriggerType(val label: String) {
    CYCLE_COUNT("Cycle"),          // Track loops N times
    BAR_COUNT("Bar"),              // Every N bars globally
    PROBABILITY("Prob"),           // X% chance every N bars
    DENSITY_ABOVE("Dens>"),        // Global density exceeds threshold
    DENSITY_BELOW("Dens<")         // Global density falls below threshold
}

@Serializable
enum class ConditionActionType(val label: String) {
    MUTATE_TRACK("Mutate"),        // Drift a track's pattern
    REGENERATE_TRACK("ReGen"),     // Clear and re-generate a track
    SHIFT_SCALE("Scale"),          // Change global scale preset
    SET_DENSITY("SetDens"),        // Set a track's Turing density
    SET_CHAOS("SetChaos"),         // Set a track's Attractor chaos
    LOAD_SNAPSHOT("LoadSnap")      // Load a composition snapshot
}

@Serializable
data class ConditionalRule(
    val id: Int,
    val enabled: Boolean = true,
    val triggerType: ConditionTriggerType = ConditionTriggerType.BAR_COUNT,
    val triggerTrackIndex: Int = 0,     // For CYCLE_COUNT: which track
    val triggerValue: Int = 4,          // Cycles/bars/percent depending on type
    val triggerThreshold: Float = 0.5f, // For DENSITY: 0.0-1.0
    val actionType: ConditionActionType = ConditionActionType.MUTATE_TRACK,
    val actionTrackIndex: Int = 0,      // Which track the action affects
    val actionValue: Float = 0.1f,      // Mutation amount / density / temperature value
    val actionScaleIndex: Int = 0,      // For SHIFT_SCALE: target ScalePreset ordinal
    val actionSnapshotKey: String = "A" // For LOAD_SNAPSHOT: which snapshot to load
)

@Serializable
data class CompositionSnapshot(
    val label: String = "A",
    val trackConfigs: List<CompositionConfig> = emptyList(),
    val trackSteps: List<List<SequencerStep>> = emptyList(),
    val scaleConfig: ScaleConfig = ScaleConfig(),
    val compositionSeed: Long = 0L,
    val conditionalRules: List<ConditionalRule> = emptyList()
)

@Serializable
data class CompositionConfig(
    val role: TrackRole = TrackRole.NONE,
    val engine: CompositionEngineType = CompositionEngineType.NONE,
    val sourceTrackIndex: Int = -1,    // which track this listens to (-1 = none)
    val turingParams: TuringParams = TuringParams(),
    val ghostParams: GhostParams = GhostParams(),
    val counterpointParams: CounterpointParams = CounterpointParams(),
    val attractorParams: AttractorParams = AttractorParams(),
    val walkParams: WalkParams = WalkParams(),
    val modulatorRouting: ModulatorRouting = ModulatorRouting(),
    val dynamics: DynamicsParams = DynamicsParams(),

    /**
     * Hold the pattern where it is instead of letting the engine carry it forward.
     *
     * An anchor develops by default — continuing its process is what makes it an engine
     * rather than a print — so this is the way back to a single repeating bar. Two of the
     * three anchors can already be locked through their own parameters: a Turing register
     * at `mutateProbability = 0` cycles with the period of its own length, so continuing
     * it is a no-op, and a Walk at zero drift is a locked loop by construction
     * ([WalkParams.isLocked]). An attractor has no such setting — an orbit always moves —
     * so without this there is no way to hold one still, and holding one still is a
     * performance gesture rather than an admission of defeat.
     */
    val freeze: Boolean = false
)

@Serializable
data class DynamicsParams(
    val velocityMin: Int = 60,          // min velocity for generated steps
    val velocityMax: Int = 127,         // max velocity
    val velocityHumanize: Float = 0f,   // 0-1, random deviation amount
    val accentEvery: Int = 0,           // accent every Nth active step (0 = off)
    val gateVariation: Float = 0f       // 0-1, how much gate length varies
)

// =====================================================================
// Acid pattern generator models
// =====================================================================

@Serializable
enum class AcidGenerationMode { RANDOM, ARCHETYPE, MOTIF, EUCLIDEAN, EVOLVE }

@Serializable
data class AcidPatternConfig(
    val mode: AcidGenerationMode = AcidGenerationMode.RANDOM,
    val rootNote: Int = 0,
    val baseOctave: Int = 3,
    val scaleIndex: Int = 0,
    val archetypeIndex: Int = 0,
    val motifIndex: Int = 0,
    val euclideanHits: Int = 5,
    val euclideanRotation: Int = 0,
    val noteWeightRoot: Int = 30,
    val noteWeightFifth: Int = 25,
    val noteWeightThird: Int = 20,
    val noteWeightOctave: Int = 15,
    /**
     * Melodic contour: how strongly note choice is pulled toward the previous
     * note. 0 = independent draws per step (pre-1.25 behaviour), 100 = almost
     * entirely stepwise motion.
     */
    val stepwiseBias: Int = 65,
    val accentOnBeat1: Int = 60,
    val accentBeforeKick: Int = 40,
    val accentOnSlide: Int = 30,
    val accentRandom: Int = 10,
    val maxConsecutiveSlides: Int = 3,
    val gateVariation: Int = 15,
    val noteDensity: Int = 75,
    val accentDensity: Int = 25,
    val slideProbability: Int = 40,
    /** Velocity for accented steps. On a 303 this drives level and filter envelope together. */
    val accentVelocity: Int = 127,
    /** Velocity for unaccented steps. */
    val baseVelocity: Int = 70,
    /**
     * Optional CC mirrored to the step velocity just before each note, so accent
     * can drive filter cutoff on synths that ignore velocity. Null = disabled.
     */
    val accentCcNumber: Int? = null,
    /** Chance a note step becomes a ratchet (re-triggered subdivision). */
    val ratchetChance: Int = 0,
    /** Upper bound on subdivisions per ratcheted step. */
    val maxRatchets: Int = 3,
    val useMasterScale: Boolean = true,
    val seed: Long? = null,
    /** When set, GENERATE reuses [seed] instead of drawing a fresh one. */
    val seedLocked: Boolean = false
)

@Serializable
data class AcidStep(
    val note: Int? = null,
    val accent: Boolean = false,
    val slide: Boolean = false,
    val gateLength: Int = 50,  // 303 staccato ~50%
    /** Subdivisions to re-trigger within the step. 1 = a single hit. */
    val ratchets: Int = 1
)

@Serializable
data class AcidPattern(
    val steps: List<AcidStep> = emptyList(),
    val generatedWithSeed: Long = 0
)

// =====================================================================
// HEADS multi-playhead mode
// =====================================================================

/**
 * One of a track's extra playheads (heads 2–4). Entry 0 of [HeadsConfig.playheads] stands for the
 * track's own playhead and is not read by playback: that one plays at the track's own rate and
 * direction, and whether it sounds is [HeadsConfig.mainPlays].
 */
@Serializable
data class PlayheadConfig(
    val enabled: Boolean = false,
    val octaveOffset: Int = 0,          // -4 to +4
    val semitoneOffset: Int = 0,        // -12 to +12
    val clockDivision: ClockDivision = ClockDivision.SIXTEENTH,
    val direction: PlayDirection = PlayDirection.FORWARD,
    val delaySteps: Int = 0,            // -15 to +15 stretto offset
    val invert: Boolean = false,
    /**
     * How loud the head plays, as a percentage of each note's own velocity: 100 plays the
     * velocities as written, 0 moves without sounding. Lets a head sit under the track instead of
     * doubling it at full strength.
     */
    val level: Int = 100
)

@Stable
@Serializable
data class HeadsConfig(
    val enabled: Boolean = false,
    val overlapProtection: Boolean = false,
    val playheads: List<PlayheadConfig> = List(4) { PlayheadConfig() },
    /**
     * Whether the track's own playhead sounds while heads are on. Off, it still moves and still
     * keeps the track's record of conditions, and only the other heads play: the steps become
     * material for them. Every head, this one included, follows the track's mute and solo.
     */
    val mainPlays: Boolean = true
)

@Serializable
data class GenericTrackConfig(
    val midiChannel: Int = 0,
    val noteNumber: Int = 36,  // C2
    val ccSliders: List<GenericCCSlider> = emptyList(),
    val label: String = "",
    val acidEnabled: Boolean = false,
    val acidConfig: AcidPatternConfig = AcidPatternConfig(),
    /**
     * Suppress *automatic* CC output for this track — bulk pushes on randomize,
     * preset load and profile apply, plus CC randomization itself.
     *
     * Moving a slider by hand still sends, so the sliders stay usable as a
     * control surface. This exists so a synth holding a carefully made sound can
     * be sequenced without the app rewriting its parameters underneath.
     */
    val ccBypass: Boolean = false,
    /**
     * Step indices the generator must leave untouched, so a good bar can be
     * pinned and the rest re-rolled. Mirrors [GenerativeConfig.randProtectedTracks],
     * one level down.
     */
    val lockedSteps: Set<Int> = emptySet()
)

// =====================================================================
// LFO models
// =====================================================================

@Serializable
enum class LfoWaveform(val label: String) {
    SINE("SIN"), TRIANGLE("TRI"), SAW_UP("SAW+"), SAW_DOWN("SAW-"),
    SQUARE("SQR"), RANDOM("RND"), SAMPLE_HOLD("S&H")
}

@Serializable
data class LfoState(
    val enabled: Boolean = false,
    val waveform: LfoWaveform = LfoWaveform.SINE,
    val rate: Int = 20,          // 0-127, mapped to frequency
    val depth: Int = 40,         // 0-127, modulation amount
    val phase: Int = 0,          // 0-127 -> 0-360 degrees
    val sync: Boolean = false,   // sync to sequencer tempo
    val genericCCSliderId: Int? = null,  // the track's CC slider it moves
    /**
     * Or one of the internal voice's settings, by engine parameter (see `VoiceTargets`), swung
     * around the part's own value. Set only when no slider is; read only while the track's
     * channel reaches the voice.
     */
    val voiceParam: Int? = null
)

/**
 * Euclidean rhythm settings for generative pattern creation.
 * Uses Bjorklund's algorithm to distribute pulses as evenly as possible.
 */
@Serializable
data class EuclideanSettings(
    val enabled: Boolean = false,
    val steps: Int = 16,         // Total steps in pattern (1-64)
    val pulses: Int = 4,         // Number of hits (0-steps)
    val rotation: Int = 0,       // Phase shift/rotation (-steps to +steps)
    val polyrhythmNum: Int = 1,  // Numerator for polyrhythmic ratio
    val polyrhythmDenom: Int = 1 // Denominator for polyrhythmic ratio
)

// =====================================================================
// Clip Launcher data models
// =====================================================================

/**
 * One track's pattern, as stored in a clip scene.
 *
 * Deliberately holds no routing. A clip used to carry `genericConfig` — MIDI channel,
 * note number, CC sliders — which neither launch path ever restored, so the model
 * promised something the launcher had decided against (ENG-014). Restoring it would mean
 * launching a pattern could repatch the track underneath it and start firing notes at
 * different hardware mid-performance; routing belongs to the project, so the field is
 * gone rather than honoured. Old scenes still load: the JSON reader ignores unknown keys.
 *
 * See [com.atomoutput.kollatz.logic.ClipOverlay] for the same boundary from the other
 * side.
 */
@Serializable
data class TrackClip(
    val trackIdx: Int,
    val steps: List<SequencerStep>,
    val stepCount: Int,
    val clockDivision: ClockDivision = ClockDivision.SIXTEENTH,
    val direction: PlayDirection = PlayDirection.FORWARD,
    val swing: Int = 50,
    val modulationLanes: List<ModulationLane> = emptyList(),
    val triggerLanes: List<TriggerLane> = emptyList(),
    val compositionConfig: CompositionConfig = CompositionConfig(),
    val acidPattern: AcidPattern? = null,
    val euclidean: EuclideanSettings = EuclideanSettings(),
    val logic: LogicSettings = LogicSettings(),
    val genericLfos: List<LfoState> = emptyList(),
    val headsConfig: HeadsConfig = HeadsConfig()
)

@Serializable
data class ClipScene(
    val id: Long = System.currentTimeMillis(),
    val name: String = "Scene",
    val trackClips: List<TrackClip> = emptyList(),
    val bpm: Int = 120,
    val speedMultiplier: Float = 1.0f,
    val scaleConfig: ScaleConfig = ScaleConfig(),
    val compositionSeed: Long = 0L
)

// =====================================================================
// Core data models
// =====================================================================

@Stable
@Serializable
data class GlitchPatch(
    val name: String = DEFAULT_NAME,
    val bpm: Int = 120,
    val masterSeed: Long = System.currentTimeMillis(),
    val tracks: List<Track> = List(8) { i ->
        Track(id = i, genericConfig = GenericTrackConfig(midiChannel = i))
    },
    val isHalfTime: Boolean = false,  // Legacy — migrated to speedMultiplier on load
    val speedMultiplier: Float = 1.0f,  // 0.25, 0.5, 0.75, 1.0, 1.5, 2.0
    val isBeatRepeat: Boolean = false,
    val beatRepeatLength: Int = 4,
    val masterSwing: Int = 50,
    val isFillActive: Boolean = false,
    val patternPlayCount: Int = 0,
    val paramScatter: Int = 0,
    val useExternalClock: Boolean = false,
    val sendMidiClock: Boolean = false,
    val masterGenerative: Boolean = false,
    val masterGenerativeBars: Int = 4,  // bars until master re-randomizes everything
    val randSettings: RandSettings = RandSettings(),
    val masterDensity: Int = 35,     // 0-100%, global trigger density for RAND
    val randIntensity: Int = 100,  // 0-100%, how much RAND changes from current state
    val randProtectedTracks: Set<Int> = emptySet(),  // track indices excluded from GEN randomization
    val vectorPad: VectorPadState = VectorPadState(),
    /** Read by validation alone, to migrate a Volca project: see [DeviceMode]. */
    val deviceMode: DeviceMode = DeviceMode.GENERIC,
    /**
     * What a note sounds like on each channel, when the channel is routed inward.
     *
     * Here rather than in `DeviceSettings` — where the channel *destinations* live — because
     * this is a sound and a sound belongs to the music. See [InternalParts] for what follows
     * from that when a preset built on a different channel layout is loaded.
     */
    val internalParts: InternalParts = InternalParts(),
    val scaleConfig: ScaleConfig = ScaleConfig(),
    val midiThrottleProfile: MidiThrottleProfile = MidiThrottleProfile.STANDARD,
    val clipScenes: List<ClipScene> = emptyList(),
    /** Scenes to play one after another when the chain is on, by id; a scene may appear twice. */
    val sceneChain: List<Long> = emptyList(),
    /** How many bars each place in the chain plays for. */
    val chainBars: Int = 4,
    val compositionSeed: Long = System.currentTimeMillis(),
    val conditionalRules: List<ConditionalRule> = emptyList(),
    val compositionSnapshots: Map<String, CompositionSnapshot> = emptyMap(),
    val activeSnapshotKey: String = "",
    val compositionLiveMode: Boolean = false,
    val compositionLiveBars: Int = 4,
    val compositionDrift: Float = 0.5f,   // 0.0 = minimal change, 1.0 = maximum mutation per iteration
    val morphTargetKey: String = "",       // Snapshot key to morph toward ("" = no morph active)
    val morphBars: Int = 4,               // How many bars the morph takes
    val morphProgress: Float = 0f         // 0.0 = at source, 1.0 = fully at target
) {
    companion object {
        /** What a project is called until it is saved under a name of its own. */
        const val DEFAULT_NAME = "Untitled Glitch"

        /**
         * A new project: the defaults, with the starter kit on the first eight channels (see
         * [InternalParts.withStarterKit]). What the first launch opens and "new" makes.
         */
        fun starter(): GlitchPatch = GlitchPatch().let { it.copy(internalParts = it.internalParts.withStarterKit()) }
    }
}

// --- Derived config groups for granular UI subscription (not persisted) ---

@Stable
data class GenerativeConfig(
    val masterGenerative: Boolean = false,
    val masterGenerativeBars: Int = 4,
    val masterDensity: Int = 35,
    val randIntensity: Int = 100,
    val randSettings: RandSettings = RandSettings(),
    val randProtectedTracks: Set<Int> = emptySet(),
    val masterSeed: Long = 0L
)

@Stable
data class CompositionUiState(
    val compositionSeed: Long = 0L,
    val conditionalRules: List<ConditionalRule> = emptyList(),
    val compositionSnapshots: Map<String, CompositionSnapshot> = emptyMap(),
    val activeSnapshotKey: String = "",
    val compositionLiveMode: Boolean = false,
    val compositionLiveBars: Int = 4,
    val compositionDrift: Float = 0.5f,
    val morphTargetKey: String = "",
    val morphBars: Int = 4,
    val morphProgress: Float = 0f
)

@Stable
@Serializable
data class Track(
    val id: Int,
    val label: String = "Part ${id + 1}",
    val steps: List<SequencerStep> = List(64) { SequencerStep() },
    val stepCount: Int = 16,
    val mute: Boolean = false,
    val solo: Boolean = false,
    val clockDivision: ClockDivision = ClockDivision.SIXTEENTH,
    val swing: Int = 50,
    val direction: PlayDirection = PlayDirection.FORWARD,
    val trackScatter: Int = 0,
    val isGenerative: Boolean = false,
    val generativeBars: Int = 4,        // bars until this track re-randomizes
    val density: Int = 35,              // 0-100, trigger probability for randomization
    val offset: Int = 0,                // 0-15, playback step offset
    val randIntensity: Int = 100,       // 0-100, per-track randomization intensity
    val genericLfos: List<LfoState> = emptyList(),  // the track's LFOs, up to 8
    val euclidean: EuclideanSettings = EuclideanSettings(),
    val logic: LogicSettings = LogicSettings(),
    val genericConfig: GenericTrackConfig = GenericTrackConfig(),
    val modulationLanes: List<ModulationLane> = emptyList(),  // Polymetric modulation lanes
    val probabilityMask: Int = 0,       // 0-100: Euclidean masking intensity (0=off, 100=all masked)
    val perTrackBeatRepeatLength: Int = 0,  // 0=off, 1-8: per-track beat repeat loop length
    val perTrackFillActive: Boolean = false,  // per-track fill override
    val triggerLanes: List<TriggerLane> = emptyList(),
    val acidPattern: AcidPattern? = null,
    val compositionConfig: CompositionConfig = CompositionConfig(),
    val headsConfig: HeadsConfig = HeadsConfig(),
    /**
     * Whether a tied note carries on past the end of the pass into the next, instead of being
     * cut where the pass ends. Off by default, which is how ties have always ended.
     */
    val holdAcrossLoop: Boolean = false
)

/**
 * Polymetric modulation lane - independent parameter sequencer.
 * Each lane sequences a single parameter (pitch, drive, etc.) with its own
 * step count, clock division, and pattern.
 */
@Serializable
data class ModulationLane(
    val id: Int,
    val targetParam: ModTarget,  // serialized as a plain string: "generic.cc.3", "trigger.velocity"
    val targetDisplayName: String = "",  // Human-readable name
    val steps: List<LaneStep> = List(8) { LaneStep() },
    val stepCount: Int = 8,
    val clockDivision: ClockDivision = ClockDivision.SIXTEENTH,
    val direction: PlayDirection = PlayDirection.FORWARD,
    val isActive: Boolean = true,
    val isMuted: Boolean = false,  // Mute lane playback
    val isCollapsed: Boolean = false  // UI collapse state
)

/**
 * Single step in a modulation lane.
 * Contains CC value (0-127) for the target parameter.
 */
@Serializable
data class LaneStep(
    val value: Int = 64  // 0-127 CC value, 64 = center/neutral
)

@Stable
@Serializable
@OptIn(ExperimentalSerializationApi::class)
data class SequencerStep(
    val isActive: Boolean = false,
    val velocity: Int = 100,
    val probability: Float = 1.0f,
    val retrigCount: Int = 1,
    val retrigDecay: Int = 0,
    val microTiming: Int = 0,
    val condition: StepCondition = StepCondition.ALWAYS,
    val motionLock: MotionLock? = null,
    /**
     * How far each hit of a retrig moves in pitch from the one before, in semitones: a burst
     * that climbs or falls rather than repeating. Generic tracks only; a Volca hit has no pitch.
     */
    val retrigPitch: Int = 0,
    /**
     * Whether this step's locked CC values glide in from where each controller was, over the
     * step, rather than jump — see [com.atomoutput.kollatz.engine.LockSlide]. Generic locks only.
     */
    val slide: Boolean = false,
    /**
     * The notes this step plays, each with its own velocity, length, offset and chance.
     *
     * Empty on a drum step. A Generic track then plays its own note, with the step's
     * [velocity] and [gateLength] — see [fallbackNote].
     */
    val notes: List<StepNote> = emptyList(),
    /**
     * How long a hit that is not one of [notes] sounds, as a proportion of the step: a Volca
     * hit, a Generic track's own note on a step without notes, and the hits of a retrig.
     */
    val gateLength: Float = 1.0f,
    // ---- Before notes had their own lengths, a step kept its pitches, their velocities and
    // their ties side by side in these. They are read from old files and nothing else:
    // PatchValidation moves them into [notes] on load, and once empty they are never written.
    @SerialName("melodicNotes") @EncodeDefault(EncodeDefault.Mode.NEVER)
    val legacyPitches: List<Int> = emptyList(),
    @SerialName("noteVelocities") @EncodeDefault(EncodeDefault.Mode.NEVER)
    val legacyVelocities: Map<Int, Int> = emptyMap(),
    @SerialName("tieSteps") @EncodeDefault(EncodeDefault.Mode.NEVER)
    val legacyTieSteps: Int = 0,
    @SerialName("noteTieSteps") @EncodeDefault(EncodeDefault.Mode.NEVER)
    val legacyNoteTies: Map<Int, Int> = emptyMap()
) {
    /** The pitches of [notes], in order. */
    val pitches: List<Int> get() = notes.map { it.pitch }

    /** The note at [pitch], if this step has one. */
    fun noteAt(pitch: Int): StepNote? = notes.firstOrNull { it.pitch == pitch }

    /**
     * This step with the note at [pitch] at [velocity]. The step's own velocity follows its
     * first note, which is what the grid's velocity bar and a drum hit read.
     */
    fun withNoteVelocity(pitch: Int, velocity: Int): SequencerStep {
        val v = velocity.coerceIn(1, 127)
        val edited = notes.map { if (it.pitch == pitch) it.copy(velocity = v) else it }
        return copy(notes = edited, velocity = edited.firstOrNull()?.velocity ?: this.velocity)
    }

    /** This step with its gate, and the gate of every note on it, at [gate]. */
    fun withGate(gate: Float): SequencerStep =
        copy(gateLength = gate, notes = notes.map { it.withGate(gate.coerceIn(0f, 1f)) })

    /** This step with its velocity, and every note's, at [velocity]. */
    fun withVelocity(velocity: Int): SequencerStep {
        val v = velocity.coerceIn(1, 127)
        return copy(velocity = v, notes = notes.map { it.copy(velocity = v) })
    }

    /** The note a Generic track plays on this step when it has none of its own. */
    fun fallbackNote(pitch: Int): StepNote =
        StepNote(pitch = pitch, velocity = velocity, length = StepNote.lengthOf(gateLength, 0))

    /**
     * This step with its notes as this version stores them, moved out of the legacy fields.
     *
     * A note's length was its step's gate plus a tie — its own, or the step's. Without a tie
     * playback cut the gate just short of the next step, so a gate over 100% only reached
     * further with one. [fallbackPitch] is the Generic track's own note: an active step
     * without notes played it, and if that step had a tie it becomes a note of its own so
     * the tie is kept. Null where the track does not play a note of its own.
     */
    fun withLegacyNotesMoved(fallbackPitch: Int?): SequencerStep {
        if (legacyPitches.isEmpty() && legacyVelocities.isEmpty() && legacyTieSteps == 0 && legacyNoteTies.isEmpty()) {
            return this
        }
        val pitches = legacyPitches.ifEmpty {
            if (isActive && legacyTieSteps > 0 && fallbackPitch != null) listOf(fallbackPitch) else emptyList()
        }
        val moved = pitches.distinct().map { p ->
            StepNote(
                pitch = p,
                velocity = legacyVelocities[p] ?: velocity,
                length = StepNote.lengthOf(gateLength, legacyNoteTies[p] ?: legacyTieSteps)
            )
        }
        return copy(
            notes = notes.ifEmpty { moved },
            legacyPitches = emptyList(),
            legacyVelocities = emptyMap(),
            legacyTieSteps = 0,
            legacyNoteTies = emptyMap()
        )
    }
}

/**
 * One note on a step.
 *
 * Times are in 48ths of a step ([STEP] to a step), the unit the clock already counts in, so
 * every division — triplets and dotted ones included — lands on a whole number.
 *
 * @param length how long it sounds. Up to one [STEP] it ends before the next step; longer,
 *   it is held through the steps it reaches, and the same pitch on those steps is part of
 *   it rather than struck again (see [com.atomoutput.kollatz.engine.TieHolds]).
 * @param offset how long after its step's own time it starts, below one [STEP].
 * @param chance the chance it plays when its step does, from 0 to 1.
 */
@Stable
@Serializable
data class StepNote(
    val pitch: Int,
    val velocity: Int = 100,
    val length: Int = STEP,
    val offset: Int = 0,
    val chance: Float = 1f
) {
    /** Whole steps it reaches past its own: the steps whose start it is still sounding at. */
    val heldSteps: Int get() = ((offset + length - 1) / STEP).coerceAtLeast(0)

    /**
     * How long it sounds when its pass has [stepsLeft] steps after its own step: its length
     * less the whole steps it would hold past the end of the pass, and never ending before
     * its own step does. With no offset this is its gate plus the ties the pass has room for.
     */
    fun lengthWithin(stepsLeft: Int): Int {
        val covered = heldSteps
        val kept = covered.coerceAtMost(stepsLeft.coerceAtLeast(0))
        val end = offset + length - (covered - kept) * STEP
        return if (end > offset) end - offset else (STEP - offset).coerceAtLeast(1)
    }

    /** Whole steps past its first that its length covers — what the Tie controls set. */
    val tie: Int get() = ((length - 1) / STEP).coerceAtLeast(0)

    /** What is left after [tie], as a proportion of a step: what the Gate controls set. */
    val gate: Float get() = (length - tie * STEP) / STEP.toFloat()

    fun withTie(steps: Int): StepNote = copy(length = steps.coerceAtLeast(0) * STEP + (length - tie * STEP))

    fun withGate(proportion: Float): StepNote =
        copy(length = tie * STEP + (proportion * STEP).roundToInt().coerceIn(1, STEP))

    /** This note with a gate lane's value, if the step has one, in place of its own gate. */
    fun withLaneGate(laneGate: Float?): StepNote = if (laneGate == null) this else withGate(laneGate)

    companion object {
        /** One step, in the units [length] and [offset] are counted in. */
        const val STEP = ClockDivision.UNITS_PER_STEP

        /**
         * The length a gate and a tie gave a note before notes had lengths: the gate alone,
         * cut to a step, without a tie; the gate plus the tie with one.
         */
        fun lengthOf(gate: Float, tie: Int): Int =
            if (tie <= 0) (gate.coerceIn(0f, 1f) * STEP).roundToInt().coerceIn(1, STEP)
            else ((gate.coerceAtLeast(0f) + tie) * STEP).roundToInt().coerceAtLeast(1)
    }
}

/**
 * Piano roll clipboard entry: a note, placed relative to the copied selection's earliest step
 * and lowest pitch.
 *
 * [note] keeps the pitch it was copied at; a paste moves it by the anchor. [settings] is how
 * the step it was copied from played it, which a paste onto an empty step brings along — see
 * [com.atomoutput.kollatz.logic.NoteEdits].
 */
data class ClipboardEntry(
    val relStep: Int,
    val relNote: Int,
    val note: StepNote,
    val settings: StepSettings = StepSettings.DEFAULT
)

/**
 * What a step says about how every note on it plays: all of [SequencerStep] but the notes.
 *
 * These belong to the step rather than a note. They go where the notes go when a step's
 * notes move or are pasted onto a step with none of its own.
 */
data class StepSettings(
    val velocity: Int,
    val probability: Float,
    val retrigCount: Int,
    val retrigDecay: Int,
    val microTiming: Int,
    val condition: StepCondition,
    val motionLock: MotionLock?,
    val gateLength: Float,
    val retrigPitch: Int = 0,
    val slide: Boolean = false
) {
    fun applyTo(step: SequencerStep): SequencerStep = step.copy(
        velocity = velocity,
        probability = probability,
        retrigCount = retrigCount,
        retrigDecay = retrigDecay,
        microTiming = microTiming,
        condition = condition,
        motionLock = motionLock,
        gateLength = gateLength,
        retrigPitch = retrigPitch,
        slide = slide
    )

    companion object {
        fun of(step: SequencerStep) = StepSettings(
            velocity = step.velocity,
            probability = step.probability,
            retrigCount = step.retrigCount,
            retrigDecay = step.retrigDecay,
            microTiming = step.microTiming,
            condition = step.condition,
            motionLock = step.motionLock,
            gateLength = step.gateLength,
            retrigPitch = step.retrigPitch,
            slide = step.slide
        )

        /** A step nobody has set anything on. */
        val DEFAULT = of(SequencerStep())
    }
}

@Serializable
data class MotionLock(
    val genericCCOverrides: Map<Int, Int>? = null,  // sliderId → CC value
    /**
     * Locks on the internal voice: an [EngineParam] → its control value, 0..127, the resolution
     * the engine's own CC block takes. Sent straight to the engine ahead of the step's note.
     */
    val voiceOverrides: Map<Int, Int>? = null
)

@Serializable
data class PresetInfo(
    val filename: String,
    val name: String,
    val timestamp: Long = System.currentTimeMillis()
)

// =====================================================================
// Vector Pad models
// =====================================================================

@Serializable
data class VectorCCMapping(
    val id: Int,
    val ccNumber: Int = 1,
    val channel: Int = 0,        // 0-15 MIDI channel
    val xAmount: Int = 0,        // -100 to +100 attenuverter
    val yAmount: Int = 0,        // -100 to +100 attenuverter
    val centerValue: Int = 64,   // 0-127
    val label: String = "CC"
)

@Serializable
data class VectorPadState(
    val frozen: Boolean = false,
    val humanize: Int = 0,
    val motionEnabled: Boolean = false,
    val motionSensitivity: Int = 50,  // 0-100: tilt range (0=wide/60°, 100=narrow/15°)
    val ccMappings: List<VectorCCMapping> = emptyList()
)

@Serializable
data class TrackSound(
    val name: String,
    val genericLfos: List<LfoState> = emptyList(),
    /**
     * The internal voice on the channel the track played through, when the sound was saved.
     *
     * Null in every sound saved before voices were captured, and null means "leave the voice
     * alone" on load — not "reset it" — because a sound that never held a voice cannot say what
     * one should be.
     */
    val internal: InternalPart? = null
)

/**
 * Every track's sound, and every internal voice, saved apart from the patterns that play them.
 */
@Serializable
data class DrumKit(
    val name: String,
    val tracks: List<TrackSound>,  // one per track, in order
    val timestamp: Long = System.currentTimeMillis(),
    /** All sixteen internal voices and the engine's output level. Null in kits saved before. */
    val internalParts: InternalParts? = null
)

@Serializable
data class KitInfo(
    val filename: String,
    val name: String,
    val timestamp: Long = System.currentTimeMillis()
)

/**
 * Return this patch with its device auto-map cleared, generic as every project now is.
 *
 * Musical content — steps, patterns, sounds, per-track settings — is preserved.
 * What is reset is everything a device profile writes: CC maps, labels, channels,
 * note numbers, bypass flags, and the generic LFOs that target those now-deleted
 * CC sliders.
 *
 * Track count returns to the default.
 */
fun GlitchPatch.withDeviceConfigCleared(): GlitchPatch {
    val defaults = GlitchPatch().tracks
    val cleared = defaults.indices.map { idx ->
        val base = tracks.getOrElse(idx) { defaults[idx] }
        base.copy(
            genericConfig = GenericTrackConfig(midiChannel = idx),
            genericLfos = emptyList()
        )
    }
    return copy(deviceMode = DeviceMode.GENERIC, tracks = cleared)
}
