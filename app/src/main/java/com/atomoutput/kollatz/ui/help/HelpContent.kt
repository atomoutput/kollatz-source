package com.atomoutput.kollatz.ui.help

import android.content.res.Resources
import androidx.annotation.ArrayRes
import androidx.annotation.StringRes
import com.atomoutput.kollatz.R
import com.atomoutput.kollatz.viewmodel.PanelMode

data class HelpSection(
    val title: String,
    val bullets: List<String>
)

data class HelpTab(
    val id: String,
    val title: String,
    val intro: String,
    val sections: List<HelpSection>
)

/**
 * The structure of the GUIDE. Every word of it lives in `res/values/strings_help.xml`;
 * what is here is which resource goes where, and the tab keys, which are markings rather
 * than copy.
 *
 * Rewritten on 14 November 2026 for the fixed frame: one tab for the frame itself, one per
 * place in it (the four modes, setup and the project), and one for the engines. The old
 * guide described workspaces that no longer exist, in two editions, one per device mode;
 * Volca Drum support went the same day, so there is one edition.
 */
object HelpContent {

    /**
     * The GUIDE, with the product named [productName].
     *
     * The name is passed in rather than written into the prose because it used to be
     * written into the prose five times, in a file that agreed with the launcher label
     * only by coincidence. Callers resolve it from `R.string.app_name`, which is the
     * single source; there is deliberately no default here, because a default would be a
     * sixth copy of the literal.
     */
    fun tabs(res: Resources, productName: String): List<HelpTab> = TABS.map { it.resolve(res, productName) }

    /** The tab the guide opens at from [mode]: the one about where the reader is. */
    fun tabFor(mode: PanelMode): String = mode.name

    private class SectionSpec(@StringRes val title: Int, @ArrayRes val bullets: Int) {
        fun resolve(res: Resources) = HelpSection(res.getString(title), res.getStringArray(bullets).asList())
    }

    private class TabSpec(
        val id: String,
        @StringRes val title: Int,
        @StringRes val intro: Int,
        val sections: List<SectionSpec>
    ) {
        // Every intro takes the name whether or not it mentions it, so that adding a
        // mention to a translation is a resource edit and not a code change.
        fun resolve(res: Resources, productName: String) = HelpTab(
            id = id,
            title = res.getString(title),
            intro = res.getString(intro, productName),
            sections = sections.map { it.resolve(res) }
        )
    }

    private val TABS = listOf(
        TabSpec("FRAME", R.string.help_frame_tab, R.string.help_frame_intro, listOf(
            SectionSpec(R.string.help_frame_rows_title, R.array.help_frame_rows_bullets),
            SectionSpec(R.string.help_frame_touch_title, R.array.help_frame_touch_bullets)
        )),
        TabSpec(PanelMode.PATTERN.name, R.string.help_pattern_tab, R.string.help_pattern_intro, listOf(
            SectionSpec(R.string.help_pattern_ring_title, R.array.help_pattern_ring_bullets),
            SectionSpec(R.string.help_pattern_pages_title, R.array.help_pattern_pages_bullets)
        )),
        TabSpec(PanelMode.SOUND.name, R.string.help_sound_tab, R.string.help_sound_intro, listOf(
            SectionSpec(R.string.help_sound_voice_title, R.array.help_sound_voice_bullets),
            SectionSpec(R.string.help_sound_midi_title, R.array.help_sound_midi_bullets)
        )),
        TabSpec(PanelMode.MIX.name, R.string.help_mix_tab, R.string.help_mix_intro, listOf(
            SectionSpec(R.string.help_mix_faders_title, R.array.help_mix_faders_bullets),
            SectionSpec(R.string.help_mix_effects_title, R.array.help_mix_effects_bullets)
        )),
        TabSpec(PanelMode.PLAY.name, R.string.help_play_tab, R.string.help_play_intro, listOf(
            SectionSpec(R.string.help_play_pages_title, R.array.help_play_pages_bullets)
        )),
        TabSpec(PanelMode.SETUP.name, R.string.help_setup_tab, R.string.help_setup_intro, listOf(
            SectionSpec(R.string.help_setup_pages_title, R.array.help_setup_pages_bullets),
            SectionSpec(R.string.help_setup_volca_title, R.array.help_setup_volca_bullets)
        )),
        TabSpec(PanelMode.PROJECT.name, R.string.help_project_tab, R.string.help_project_intro, listOf(
            SectionSpec(R.string.help_project_library_title, R.array.help_project_library_bullets)
        )),
        TabSpec("ENGINES", R.string.help_engines_tab, R.string.help_engines_intro, listOf(
            SectionSpec(R.string.help_engines_turing_title, R.array.help_engines_turing_bullets),
            SectionSpec(R.string.help_engines_attractor_title, R.array.help_engines_attractor_bullets),
            SectionSpec(R.string.help_engines_ghost_title, R.array.help_engines_ghost_bullets),
            SectionSpec(R.string.help_engines_counterpoint_title, R.array.help_engines_counterpoint_bullets),
            SectionSpec(R.string.help_engines_walk_title, R.array.help_engines_walk_bullets),
            SectionSpec(R.string.help_engines_every_title, R.array.help_engines_every_bullets)
        ))
    )
}
