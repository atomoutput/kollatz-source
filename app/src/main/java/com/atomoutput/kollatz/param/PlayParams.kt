package com.atomoutput.kollatz.param

import com.atomoutput.kollatz.data.ConditionActionType
import com.atomoutput.kollatz.data.ConditionTriggerType
import com.atomoutput.kollatz.data.ConditionalRule
import com.atomoutput.kollatz.data.GlitchPatch
import com.atomoutput.kollatz.data.ScalePreset

/**
 * Play mode: what is played live rather than written. Most are commands, because the view model's
 * performance functions do more than edit the project (they reset counters, send CCs, start
 * clocks); the rules are plain edits of their list.
 */
object PlayParams {

    private fun command(key: String, name: String, domain: Domain, unit: String = "", read: (GlitchPatch) -> Float) =
        ParamSpec(ParamId(key), name, ParamScope.PATCH, domain, unit, command = true,
            read = { p, _ -> read(p) }, write = { p, _, _ -> p })

    // ---- pads ----------------------------------------------------------------------------

    /** Every track's mask at once: a performance move, read from the first track. */
    val ALL_MASK = command("patch.all.mask", "all mask", Domain.Whole(0, 100, 0), "%") {
        (it.tracks.firstOrNull()?.probabilityMask ?: 0).toFloat()
    }

    /** Every track's offset at once, read from the first track. */
    val ALL_OFFSET = command("patch.all.offset", "all offset", Domain.Whole(0, 63, 0, signed = true)) {
        (it.tracks.firstOrNull()?.offset ?: 0).toFloat()
    }

    // ---- xy ------------------------------------------------------------------------------

    val XY_FREEZE = command("patch.xy.freeze", "freeze", onOff()) { if (it.vectorPad.frozen) 1f else 0f }
    val XY_HUMANIZE = command("patch.xy.humanize", "humanize", Domain.Whole(0, 100, 0), "%") { it.vectorPad.humanize.toFloat() }
    val XY_MOTION = command("patch.xy.motion", "tilt", onOff()) { if (it.vectorPad.motionEnabled) 1f else 0f }

    /** One of the pad's CC mappings, by its place in the list. Plain edits, as the mapping editor makes them. */
    private fun mapping(key: String, name: String, domain: Domain, read: (com.atomoutput.kollatz.data.VectorCCMapping) -> Float,
                        write: (com.atomoutput.kollatz.data.VectorCCMapping, Float) -> com.atomoutput.kollatz.data.VectorCCMapping) =
        ParamSpec(ParamId(key), name, ParamScope.MAPPING, domain,
            read = { p, a -> p.vectorPad.ccMappings.getOrNull(a.index)?.let(read) },
            write = { p, a, v ->
                val old = p.vectorPad.ccMappings.getOrNull(a.index) ?: return@ParamSpec p
                val new = write(old, v)
                if (new == old) p else p.copy(vectorPad = p.vectorPad.copy(ccMappings = p.vectorPad.ccMappings.toMutableList().also { it[a.index] = new }))
            })

    val MAP_CC = mapping("xy.map.cc", "cc", Domain.Whole(0, 127, 1, digits = 3), { it.ccNumber.toFloat() }) { m, v -> m.copy(ccNumber = v.toInt()) }
    val MAP_CHANNEL = mapping("xy.map.channel", "channel", Domain.Choice(List(16) { "%02d".format(it + 1) }), { it.channel.toFloat() }) { m, v -> m.copy(channel = v.toInt()) }
    val MAP_X = mapping("xy.map.x", "x amount", Domain.Whole(-100, 100, 0, signed = true, digits = 3), { it.xAmount.toFloat() }) { m, v -> m.copy(xAmount = v.toInt()) }
    val MAP_Y = mapping("xy.map.y", "y amount", Domain.Whole(-100, 100, 0, signed = true, digits = 3), { it.yAmount.toFloat() }) { m, v -> m.copy(yAmount = v.toInt()) }
    val MAP_CENTRE = mapping("xy.map.centre", "centre", Domain.Whole(0, 127, 64, digits = 3), { it.centerValue.toFloat() }) { m, v -> m.copy(centerValue = v.toInt()) }

    // ---- gen -----------------------------------------------------------------------------

    /** The project-wide organism: every engine iterating by itself every few bars. */
    val ORGANISM = command("patch.gen.organism", "organism", onOff()) { if (it.compositionLiveMode) 1f else 0f }
    val ORGANISM_BARS = command("patch.gen.bars", "every", Domain.Whole(1, 32, 4), "bars") { it.compositionLiveBars.toFloat() }
    val ORGANISM_DRIFT = command("patch.gen.drift", "drift", Domain.Continuous(0f, 1f, 0.5f, shown = 100f), "%") { it.compositionDrift }

    // ---- scenes --------------------------------------------------------------------------

    /** How many bars each place in the scene chain plays before the next. */
    val CHAIN_BARS = patchParam("patch.chain.bars", "bars", Domain.Whole(1, 32, 4), "bars",
        read = { it.chainBars.toFloat() }, write = { p, v -> p.copy(chainBars = v.toInt()) })

    // ---- rules ---------------------------------------------------------------------------

    /** A rule, by its place in the project's list: the address's index. Plain edits, as the rule editor makes them. */
    private fun rule(
        key: String, name: String, domain: Domain, unit: String = "",
        domainOf: ((GlitchPatch, ParamAddress) -> Domain?)? = null,
        labelOf: ((GlitchPatch, ParamAddress) -> String?)? = null,
        read: (ConditionalRule) -> Float,
        write: (ConditionalRule, Float) -> ConditionalRule
    ) = ParamSpec(ParamId(key), name, ParamScope.RULE, domain, unit, labelOf = labelOf, domainOf = domainOf,
        read = { p, a -> p.conditionalRules.getOrNull(a.index)?.let(read) },
        write = { p, a, v ->
            val old = p.conditionalRules.getOrNull(a.index) ?: return@ParamSpec p
            val new = write(old, v)
            if (new == old) p else p.copy(conditionalRules = p.conditionalRules.toMutableList().also { it[a.index] = new })
        })

    private val R = ConditionalRule(id = 0)

    val RULE_ON = rule("rule.on", "plays", onOff(1), read = { if (it.enabled) 1f else 0f }, write = { r, v -> r.copy(enabled = v >= 1f) })
    val RULE_WHEN = rule("rule.when", "when", Domain.Choice(ConditionTriggerType.entries.map { it.label.lowercase() }, R.triggerType.ordinal),
        read = { it.triggerType.ordinal.toFloat() }, write = { r, v -> r.copy(triggerType = ConditionTriggerType.entries[v.toInt()]) })
    val RULE_TRACK = rule("rule.track", "watches", Domain.Choice(trackChoices()),
        read = { it.triggerTrackIndex.toFloat() }, write = { r, v -> r.copy(triggerTrackIndex = v.toInt()) })
    val RULE_COUNT = rule("rule.count", "count", Domain.Whole(1, 64, R.triggerValue),
        read = { it.triggerValue.toFloat() }, write = { r, v -> r.copy(triggerValue = v.toInt()) })
    val RULE_THRESHOLD = rule("rule.threshold", "threshold", Domain.Continuous(0f, 1f, R.triggerThreshold, shown = 100f), "%",
        read = { it.triggerThreshold }, write = { r, v -> r.copy(triggerThreshold = v) })
    val RULE_DO = rule("rule.do", "does", Domain.Choice(ConditionActionType.entries.map { it.label.lowercase() }, R.actionType.ordinal),
        read = { it.actionType.ordinal.toFloat() }, write = { r, v -> r.copy(actionType = ConditionActionType.entries[v.toInt()]) })
    val RULE_TARGET = rule("rule.target", "to track", Domain.Choice(trackChoices()),
        read = { it.actionTrackIndex.toFloat() }, write = { r, v -> r.copy(actionTrackIndex = v.toInt()) })

    private val SNAPSHOTS = listOf("A", "B", "C", "D")

    /**
     * What the action does it with, which depends on the action: a scale for "scale", a snapshot
     * for "load snapshot", an amount for everything else.
     */
    val RULE_AMOUNT = rule("rule.amount", "amount", Domain.Continuous(0f, 1f, R.actionValue, shown = 100f),
        domainOf = { p, a ->
            when (p.conditionalRules.getOrNull(a.index)?.actionType) {
                ConditionActionType.SHIFT_SCALE -> Domain.Choice(ScalePreset.entries.map { it.label.lowercase() })
                ConditionActionType.LOAD_SNAPSHOT -> Domain.Choice(SNAPSHOTS.map { it.lowercase() })
                else -> null
            }
        },
        labelOf = { p, a ->
            when (p.conditionalRules.getOrNull(a.index)?.actionType) {
                ConditionActionType.SHIFT_SCALE -> "scale"
                ConditionActionType.LOAD_SNAPSHOT -> "snapshot"
                else -> null
            }
        },
        read = { r ->
            when (r.actionType) {
                ConditionActionType.SHIFT_SCALE -> r.actionScaleIndex.toFloat()
                ConditionActionType.LOAD_SNAPSHOT -> SNAPSHOTS.indexOf(r.actionSnapshotKey).coerceAtLeast(0).toFloat()
                else -> r.actionValue
            }
        },
        write = { r, v ->
            when (r.actionType) {
                ConditionActionType.SHIFT_SCALE -> r.copy(actionScaleIndex = v.toInt())
                ConditionActionType.LOAD_SNAPSHOT -> r.copy(actionSnapshotKey = SNAPSHOTS[v.toInt()])
                else -> r.copy(actionValue = v)
            }
        })

    val rules: List<ParamSpec> = listOf(RULE_ON, RULE_WHEN, RULE_TRACK, RULE_COUNT, RULE_THRESHOLD, RULE_DO, RULE_TARGET, RULE_AMOUNT)

    val all: List<ParamSpec> = listOf(ALL_MASK, ALL_OFFSET, XY_FREEZE, XY_HUMANIZE, XY_MOTION, MAP_CC, MAP_CHANNEL, MAP_X, MAP_Y, MAP_CENTRE,
        ORGANISM, ORGANISM_BARS, ORGANISM_DRIFT, CHAIN_BARS) + rules
}
