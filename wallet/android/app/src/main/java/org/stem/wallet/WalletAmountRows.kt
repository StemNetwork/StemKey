package org.stem.wallet

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import java.text.DecimalFormatSymbols

internal data class WalletAmount(val number: String, val unit: String, val style: TextStyle) {
    val numberStyle get() = style.copy(fontFeatureSettings = "tnum", textDirection = TextDirection.Ltr)
}

internal class AmountColumns(
    private val fractionWidths: Map<WalletAmount, Dp>,
    private val fractionWidth: Dp,
    private val integerWidth: Dp,
    val unitWidth: Dp,
) {
    val numberWidth get() = integerWidth + fractionWidth
    val width get() = numberWidth + 6.dp + unitWidth
    fun endPadding(amount: WalletAmount) = fractionWidth - fractionWidths.getValue(amount)
}

@Composable
internal fun rememberAmountColumns(amounts: List<WalletAmount>, unitStyle: TextStyle): AmountColumns {
    val separator = DecimalFormatSymbols.getInstance(walletLocale()).decimalSeparator
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    return remember(amounts, unitStyle, separator, measurer, density) {
        fun width(text: String, style: TextStyle) = measurer.measure(text, style, softWrap = false).size.width
        val integers = amounts.associateWith { width(it.number.substringBefore(separator), it.numberStyle) }
        val fractions = integers.mapValues { (amount, integer) ->
            with(density) { (width(amount.number, amount.numberStyle) - integer).coerceAtLeast(0).toDp() }
        }
        with(density) {
            AmountColumns(fractions, fractions.values.maxOrNull() ?: 0.dp,
                (integers.values.maxOrNull() ?: 0).toDp(), (amounts.maxOfOrNull { width(it.unit, unitStyle) } ?: 0).toDp())
        }
    }
}

@Composable
internal fun WalletAmountRow(label: String, amount: WalletAmount, columns: AmountColumns, modifier: Modifier = Modifier,
    labelStyle: TextStyle = MaterialTheme.typography.bodySmall, unitStyle: TextStyle = MaterialTheme.typography.bodySmall,
    labelIsPrimary: Boolean = false, spokenAmount: String = "${amount.number} ${amount.unit}".trimEnd()) {
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    val labelColor = if (labelIsPrimary) MaterialTheme.colorScheme.onSurface else color
    val description = Modifier.clearAndSetSemantics { text = AnnotatedString(spokenAmount) }
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val labelWidth = remember(label, labelStyle, measurer, density) {
        with(density) { measurer.measure(label, labelStyle, softWrap = false).size.width.toDp() }
    }
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val fitsAmount = columns.width <= maxWidth
        val inline = fitsAmount && columns.width + labelWidth + 12.dp <= maxWidth
        val value: @Composable (Modifier) -> Unit = { valueModifier ->
            if (fitsAmount) {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    Row(valueModifier.then(description).width(columns.width), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(amount.number, Modifier.width(columns.numberWidth).padding(end = columns.endPadding(amount)).alignByBaseline(),
                            textAlign = TextAlign.End, style = amount.numberStyle, maxLines = 1, softWrap = false)
                        if (columns.unitWidth > 0.dp) {
                            Text(amount.unit, Modifier.width(columns.unitWidth).alignByBaseline(),
                                style = unitStyle, color = color, maxLines = 1, softWrap = false)
                        }
                    }
                }
            } else {
                val text = buildAnnotatedString {
                    append(amount.number)
                    if (amount.unit.isNotEmpty()) {
                        append(' ')
                        withStyle(unitStyle.toSpanStyle().copy(color = color)) { append(amount.unit) }
                    }
                }
                Text(text, valueModifier.fillMaxWidth().then(description), textAlign = TextAlign.End, style = amount.numberStyle)
            }
        }
        if (inline) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(label, color = labelColor, style = labelStyle)
                value(Modifier)
            }
        } else {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(label, color = labelColor, style = labelStyle)
                value(Modifier.align(Alignment.End))
            }
        }
    }
}
