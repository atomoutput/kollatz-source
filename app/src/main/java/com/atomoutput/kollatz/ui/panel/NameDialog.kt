package com.atomoutput.kollatz.ui.panel

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.atomoutput.kollatz.R
import com.atomoutput.kollatz.ui.components.DialogImmersiveModeWithKeyboard

/**
 * A name typed in: the one thing the frame cannot do with a drag. Saving to the library,
 * renaming a scene and naming a CC slider all come here.
 *
 * The [initial] name starts selected, so typing replaces it and a tap keeps it. When the name
 * matches one of [taken], ignoring case, the dialog says it will replace it and the key says
 * "replace", as saving over a library entry does. At most [limit] characters.
 */
@Composable
internal fun NameDialog(
    title: String,
    initial: String,
    taken: List<String> = emptyList(),
    limit: Int = 32,
    onDone: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var field by remember { mutableStateOf(TextFieldValue(initial, TextRange(0, initial.length))) }
    val name = field.text.trim()
    val replaces = taken.firstOrNull { it.equals(name, ignoreCase = true) }
    val focus = remember { FocusRequester() }
    fun done() { if (name.isNotEmpty()) onDone(name) }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        DialogImmersiveModeWithKeyboard()
        Column(
            Modifier.widthIn(max = 360.dp).fillMaxWidth().padding(horizontal = 16.dp)
                .background(Panel.Ground).border(1.dp, Panel.Hairline).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(title, style = Panel.Word.copy(color = Panel.Ink))
            BasicTextField(
                value = field,
                onValueChange = { if (it.text.length <= limit) field = it },
                singleLine = true,
                textStyle = Panel.Large,
                cursorBrush = SolidColor(Panel.Ink),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { done() }),
                decorationBox = { inner ->
                    Column {
                        inner()
                        Box(Modifier.fillMaxWidth().padding(top = 4.dp).height(1.dp).background(Panel.Hairline))
                    }
                },
                modifier = Modifier.fillMaxWidth().focusRequester(focus)
            )
            if (replaces != null) {
                Text(stringResource(R.string.frame_name_replaces, replaces), style = Panel.Small.copy(color = Panel.Signal))
            }
            Row(Modifier.fillMaxWidth().height(48.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                WordKey(stringResource(R.string.frame_name_cancel), on = false, modifier = Modifier.weight(1f).fillMaxHeight()) { onDismiss() }
                WordKey(stringResource(if (replaces != null) R.string.frame_name_replace else R.string.frame_name_done),
                    on = name.isNotEmpty(), modifier = Modifier.weight(1f).fillMaxHeight()) { done() }
            }
        }
    }
    LaunchedEffect(Unit) { focus.requestFocus() }
}
