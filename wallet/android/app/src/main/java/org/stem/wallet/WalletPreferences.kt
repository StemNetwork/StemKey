package org.stem.wallet

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

@Composable
internal fun PreferenceSection(label: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Text(label, Modifier.padding(top = 8.dp, bottom = 4.dp),
            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        content()
    }
}

@Composable
internal fun PreferenceRow(label: String, value: String? = null, enabled: Boolean = true, tag: String? = null,
    icon: Int? = null, stackValue: Boolean = false, action: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val semantics = if (tag == null) Modifier else Modifier.testTag(tag)
    val hasValue = !value.isNullOrBlank()
    val labelColor = if (enabled) colors.onSurface else colors.onSurfaceVariant
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val stacked = hasValue && (stackValue || maxWidth < 300.dp || LocalDensity.current.fontScale > 1.25f)
        Row(semantics.fillMaxWidth().heightIn(min = ControlHeight).clip(MaterialTheme.shapes.medium)
            .clickable(enabled = enabled, role = Role.Button, onClick = action).padding(vertical = 5.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (icon != null) WalletGlyph(icon, color = colors.onSurfaceVariant)
            if (stacked) Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(label, style = MaterialTheme.typography.titleMedium, color = labelColor)
                Text(value.orEmpty(), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            } else {
                Text(label, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = labelColor)
                if (hasValue) Text(value.orEmpty(), Modifier.weight(0.85f), textAlign = TextAlign.End,
                    style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            }
            WalletGlyph(R.drawable.stemkey_ic_caret_right, 16.dp, color = colors.onSurfaceVariant)
        }
    }
    HorizontalDivider(color = colors.outlineVariant)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun <T> PreferenceChoiceSheet(title: String, options: List<T>, selection: T, label: (T) -> Int,
    tag: (T) -> String, onDismiss: () -> Unit, onSelect: (T) -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, bottom = 24.dp).selectableGroup(),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.headlineSmall)
            options.forEach { option ->
                val selected = selection == option
                Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag(tag(option))
                    .selectable(selected, role = Role.RadioButton) { onSelect(option) },
                    horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected, onClick = null)
                    Text(stringResource(label(option)), style = MaterialTheme.typography.bodyLarge)
                }
            }
        }
    }
}
