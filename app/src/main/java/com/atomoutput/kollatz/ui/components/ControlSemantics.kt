package com.atomoutput.kollatz.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics

/**
 * What a tappable control actually is, as opposed to what it looks like.
 *
 * UX-002: `Role` appeared nowhere in this app — the only matches for the word were
 * [com.atomoutput.kollatz.data.TrackRole], a domain enum about composition. Every control was
 * a `Box` with `Modifier.clickable`, which tells an accessibility service that something can
 * be tapped and nothing else: not whether it is a button or a switch, and not whether it is
 * currently on. A screen reader user could hear "EUCL", tap it, and get no confirmation that
 * anything had happened, because nothing in the tree had changed as far as the framework knew.
 *
 * The distinction matters because [PanelButton] is three controls wearing one costume, and
 * they are not interchangeable to anyone listening rather than looking:
 *
 * - [Action] — RAND, CLEAR, SNAPSHOT. Something happens; there is no "on". 83 of the 174 call
 *   sites passed a literal `false` for the active flag, purely to select the inactive colour.
 * - [Toggle] — MUTE, SOLO, EUCL, FREEZE. Genuinely on or off, and the state is the point.
 * - [Selection] — L1 / L2 / L1-2, SPLIT / SINGLE. One of a set, where turning this one on is
 *   what turns its neighbour off.
 *
 * Announcing an [Action] as a switch would be worse than the bug it replaced: RAND would be
 * read as "off", tapped, and read as "off" again, which describes a broken switch rather than
 * a working button. So the kind is stated at the call site and defaults to the one that
 * claims least.
 */
enum class ControlKind { Action, Toggle, Selection }

/**
 * Makes a control tappable *and* describable in one place.
 *
 * The on/off and selected states come from [toggleable] and [selectable] rather than from a
 * hand-written `stateDescription`, which is the part worth being deliberate about. Those
 * modifiers populate the framework's own `ToggleableState` and `Selected` properties, so
 * TalkBack says "on", "off" and "selected" in the user's language. A literal
 * `stateDescription = "on"` would be an English string shipped inside a code path that
 * UX-017 has just finished pulling English out of.
 *
 * [label] is only needed when the visible content is not text. A [PanelButton] with a
 * `content` slot draws an icon or a canvas and never renders its label, so without this the
 * control is not merely unroled — it is unnamed, and a screen reader reaches it and has
 * nothing at all to say.
 */
fun Modifier.controlSemantics(
    kind: ControlKind,
    active: Boolean,
    label: String? = null,
    enabled: Boolean = true,
    onClick: () -> Unit
): Modifier {
    val named = if (label != null) this.semantics { contentDescription = label } else this
    return when (kind) {
        ControlKind.Action -> named.clickable(
            enabled = enabled,
            role = Role.Button,
            onClick = onClick
        )
        ControlKind.Toggle -> named.toggleable(
            value = active,
            enabled = enabled,
            role = Role.Switch,
            onValueChange = { onClick() }
        )
        // RadioButton rather than Tab: these pick a setting and stay on the screen they are
        // on. Tab implies the content beside it is being swapped, which is true of two of
        // these twenty and misleading about the rest.
        ControlKind.Selection -> named.selectable(
            selected = active,
            enabled = enabled,
            role = Role.RadioButton,
            onClick = onClick
        )
    }
}
