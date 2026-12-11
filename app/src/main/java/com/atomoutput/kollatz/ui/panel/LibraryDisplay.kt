package com.atomoutput.kollatz.ui.panel

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.atomoutput.kollatz.data.PresetInfo

/** Rows a library page shows: eight, as the plan pages every list. */
internal const val LIBRARY_ROWS = 8

/**
 * A list from the library, eight rows to a page and never scrolled: a row's name and when it was
 * saved, the chosen one a white field. Tap to choose, and tap again to let go; hold for load or
 * delete. Above, what is open ([open]) and which page of how many.
 *
 * With no row chosen, the bank's export writes what is open, unsaved, so the line naming it is
 * lit then and dimmed while a row is chosen. Tapping that line lets the chosen row go: [onChoose]
 * hears -1.
 */
@Composable
internal fun LibraryDisplay(
    items: List<PresetInfo>,
    selected: Int,
    page: Int,
    side: Dp,
    onChoose: (Int) -> Unit,
    actions: (Int) -> List<RingAction>,
    open: String? = null,
    empty: String = ""
) {
    val pages = ((items.size + LIBRARY_ROWS - 1) / LIBRARY_ROWS).coerceAtLeast(1)
    val shown = page.coerceIn(0, pages - 1)
    val format = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT)
    val noRow = selected !in items.indices
    Column(Modifier.size(side).background(Panel.Ground).padding(8.dp)) {
        // What is open, then where in the list this is: the project's name is said nowhere else.
        Row(
            Modifier.fillMaxWidth().padding(bottom = 6.dp)
                .semantics { contentDescription = open.orEmpty(); this.selected = noRow }
                .panelPress(key = "open", onTap = { onChoose(-1) }, actions = { emptyList() })
                .padding(start = 6.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(open.orEmpty(), style = Panel.Word.copy(color = if (noRow) Panel.Ink else Panel.Secondary), maxLines = 1,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            Text(if (pages > 1) "${shown + 1} / $pages" else "", style = Panel.Small)
        }
        if (items.isEmpty() && empty.isNotEmpty()) {
            Text(empty, style = Panel.Small, modifier = Modifier.padding(start = 8.dp, top = 8.dp))
            return@Column
        }
        for (row in 0 until LIBRARY_ROWS) {
            val k = shown * LIBRARY_ROWS + row
            val item = items.getOrNull(k)
            val on = k == selected && item != null
            Box(
                Modifier.fillMaxWidth().weight(1f).padding(2.dp).background(if (on) Panel.Ink else Panel.Ground)
                    .semantics { contentDescription = item?.name ?: ""; this.selected = on }
                    .panelPress(key = k, onTap = { if (item != null) onChoose(k) }, actions = { if (item == null) emptyList() else actions(k) }),
                contentAlignment = Alignment.CenterStart
            ) {
                if (item != null) Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(item.name.lowercase(), style = Panel.Word.copy(color = if (on) Panel.Ground else Panel.Ink), maxLines = 1,
                        overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(start = 8.dp))
                    Text(format.format(java.util.Date(item.timestamp)), style = Panel.Small.copy(color = if (on) Panel.Ground else Panel.Secondary),
                        modifier = Modifier.width(96.dp))
                }
            }
        }
    }
}
