package com.atomoutput.kollatz.ui.help

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.atomoutput.kollatz.R
import com.atomoutput.kollatz.ui.panel.Panel
import com.atomoutput.kollatz.ui.panel.WordKey
import com.atomoutput.kollatz.viewmodel.PanelMode

/**
 * The GUIDE, drawn over the frame in the frame's own terms: the ground, white for what matters
 * and grey for the rest, words as keys. Two rows of tab keys, four to a row, so no word is
 * squeezed; then the tab, read top to bottom. It is the one place that scrolls, because it is
 * reading, not playing.
 *
 * It opens at the tab about [mode], the place the reader came from.
 */
@Composable
fun HelpOverlay(mode: PanelMode, onDismiss: () -> Unit) {
    val productName = stringResource(R.string.app_name)
    // Resolved once rather than per bullet: a locale change recreates the activity (the
    // manifest does not claim `locale` in configChanges), so this cannot outlive its language.
    val resources = LocalContext.current.resources
    val tabs = remember(productName, resources) { HelpContent.tabs(resources, productName) }
    var selected by remember(mode) { mutableStateOf(HelpContent.tabFor(mode)) }
    val tab = tabs.firstOrNull { it.id == selected } ?: tabs.first()
    val list = rememberLazyListState()
    LaunchedEffect(tab.id) { list.scrollToItem(0) }
    BackHandler(onBack = onDismiss)

    Column(Modifier.fillMaxSize().background(Panel.Ground)) {
        Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 16.dp)) {
            Text(stringResource(R.string.help_title), style = Panel.Large,
                modifier = Modifier.weight(1f).padding(top = 8.dp).semantics { heading() })
            WordKey(stringResource(R.string.help_close), on = false, modifier = Modifier.width(96.dp).fillMaxHeight()) { onDismiss() }
        }
        for (row in tabs.chunked(4)) {
            Row(Modifier.fillMaxWidth().height(48.dp).padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for (t in row) {
                    WordKey(t.title, on = t.id == tab.id, modifier = Modifier.weight(1f).fillMaxHeight()) { selected = t.id }
                }
            }
        }
        Box(Modifier.fillMaxWidth().padding(top = 8.dp).height(1.dp).background(Panel.Hairline))
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = list) {
            item {
                Text(bright(tab.intro), style = Panel.Word.copy(fontSize = 16.sp, lineHeight = 24.sp),
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp))
            }
            for (section in tab.sections) {
                item(key = tab.id + section.title) {
                    Text(section.title.lowercase(), style = Panel.Number,
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 4.dp).semantics { heading() })
                }
                items(section.bullets) { bullet ->
                    Text(bright(bullet), style = Panel.Word.copy(fontSize = 14.sp, lineHeight = 21.sp),
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
                }
            }
            item { Box(Modifier.height(32.dp)) }
        }
    }
}

/** The copy's `**` pairs: what they enclose in white, the rest in the grey it is set in. */
private fun bright(text: String) = buildAnnotatedString {
    val parts = text.split("**")
    // An odd count of markers leaves the last part unclosed: it is printed as written.
    val closed = if (parts.size % 2 == 1) parts.size else parts.size - 1
    for ((i, part) in parts.withIndex()) {
        when {
            i >= closed -> append("**$part")
            i % 2 == 1 -> withStyle(SpanStyle(color = Panel.Ink)) { append(part) }
            else -> append(part)
        }
    }
}
