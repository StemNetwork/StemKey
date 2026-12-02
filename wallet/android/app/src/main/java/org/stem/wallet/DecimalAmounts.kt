package org.stem.wallet

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import java.math.BigInteger
import java.text.DecimalFormatSymbols
import java.util.Locale

private val nativeLimit = BigInteger.ONE.shiftLeft(64) - BigInteger.ONE
private val tokenLimit = BigInteger.ONE.shiftLeft(128) - BigInteger.ONE
private val canonicalFormat = Regex("[0-9]+(?:\\.[0-9]*)?")

internal fun normalizeDecimalText(input: String, locale: Locale): String? {
    val decimal = DecimalFormatSymbols.getInstance(locale).decimalSeparator
    return buildString {
        for (character in input.trim()) {
            val digit = character.digitToIntOrNull()
            when {
                digit != null -> append('0' + digit)
                character == decimal || (locale.language == "zh" && character == '．') -> append('.')
                else -> return null
            }
        }
    }
}

internal fun localizedDecimal(canonical: String, locale: Locale): String {
    val symbols = DecimalFormatSymbols.getInstance(locale)
    return canonical.map { character ->
        when (character) {
            '.' -> symbols.decimalSeparator
            in '0'..'9' -> symbols.zeroDigit + (character - '0')
            else -> character
        }
    }.joinToString("")
}

internal enum class DecimalProblem {
    FORMAT, PRECISION, RANGE, POSITIVE
}

internal data class DecimalValue(val canonical: String? = null, val problem: DecimalProblem? = null) {
    fun exceeds(available: String?): Boolean =
        canonical != null && available != null && canonical.toBigDecimal() > available.toBigDecimal()
}

internal class PaymentFieldFocus {
    val location = BringIntoViewRequester()
    private val focus = FocusRequester()
    var pending by mutableStateOf(false)
        private set
    var requested by mutableStateOf(false)
        private set

    fun request() {
        requested = true
        pending = true
    }

    @Composable
    fun modifier(onReveal: () -> Unit = {}): Modifier {
        LaunchedEffect(pending) {
            if (pending) {
                onReveal()
                focus.requestFocus()
                location.bringIntoView()
                pending = false
            }
        }
        return Modifier.focusRequester(focus).bringIntoViewRequester(location)
    }
}

@Composable
internal fun PaymentCorrection(message: String, field: PaymentFieldFocus, enabled: Boolean, reveal: () -> Unit = {}) {
    WalletTextButton(onClick = { reveal(); field.request() }, enabled = enabled, icon = R.drawable.stemkey_ic_warning,
        modifier = Modifier.fillMaxWidth().testTag("payment-fix-field")) {
        Text(message, Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
        WalletGlyph(R.drawable.stemkey_ic_caret_right, 16.dp)
    }
}

internal fun normalizedPaymentAddress(model: WalletModel, chain: RecipientChain, address: String): String? {
    if (address.isBlank() || PaymentRequest.looksLike(address)) return null
    return runCatching { model.normalizeRecipient(chain, address.trim()) }.getOrNull()
}

@Composable
internal fun paymentAddressError(chain: RecipientChain, address: String, otherChain: RecipientChain?): String =
    when {
        address.isBlank() -> stringResource(R.string.payment_recipient_required, chain.label)
        otherChain != null -> stringResource(R.string.payment_recipient_other_chain, otherChain.label, chain.label)
        else -> stringResource(R.string.payment_recipient_invalid, chain.label)
    }

internal fun matchingOtherPaymentChain(model: WalletModel, chain: RecipientChain, address: String): RecipientChain? {
    val other = if (chain == RecipientChain.CKB) RecipientChain.STEM else RecipientChain.CKB
    return other.takeIf { normalizedPaymentAddress(model, it, address) != null }
}

internal data class DecimalInput(val text: String = "", val inputLocale: String? = null) {
    private fun normalized() = normalizeDecimalText(text, inputLocale?.let(Locale::forLanguageTag) ?: Locale.ROOT)

    fun display(locale: Locale): String {
        if (inputLocale == locale.toLanguageTag()) return text
        val value = normalized()?.takeIf { it.isEmpty() || canonicalFormat.matches(it) } ?: return text
        return localizedDecimal(value, locale)
    }

    fun capacity(allowZero: Boolean = false) = read(8, nativeLimit, allowZero)

    fun token(decimals: Int) = read(decimals, tokenLimit, allowZero = false)

    private fun read(decimals: Int, limit: BigInteger, allowZero: Boolean): DecimalValue {
        if (text.length > MAX_LENGTH) return DecimalValue(problem = DecimalProblem.RANGE)
        if (text.isBlank()) return DecimalValue()
        val canonical = normalized()?.takeIf(canonicalFormat::matches) ?: return DecimalValue(problem = DecimalProblem.FORMAT)
        if (canonical.substringAfter('.', "").length > decimals) return DecimalValue(problem = DecimalProblem.PRECISION)
        val number = canonical.toBigDecimal()
        if (number.movePointRight(decimals).toBigIntegerExact() > limit) return DecimalValue(problem = DecimalProblem.RANGE)
        if (!allowZero && number.signum() == 0) return DecimalValue(problem = DecimalProblem.POSITIVE)
        return DecimalValue(number.stripTrailingZeros().toPlainString())
    }

    companion object {
        private const val MAX_LENGTH = 128

        fun edited(value: String, locale: Locale) = DecimalInput(value.take(MAX_LENGTH + 1), locale.toLanguageTag())

        val Saver = Saver<DecimalInput, Any>(
            save = { arrayListOf(it.text, it.inputLocale.orEmpty()) },
            restore = { saved ->
                when (saved) {
                    is String -> DecimalInput(saved)
                    is List<*> -> (saved.firstOrNull() as? String)?.let {
                        DecimalInput(it, (saved.getOrNull(1) as? String)?.ifEmpty { null })
                    }
                    else -> null
                }
            },
        )
    }
}

@Composable
internal fun DecimalValue.errorMessage(decimals: Int = 8): String? = when (problem) {
    DecimalProblem.FORMAT -> stringResource(R.string.error_decimal_format,
        DecimalFormatSymbols.getInstance(walletLocale()).decimalSeparator.toString())
    DecimalProblem.PRECISION -> if (decimals == 0) stringResource(R.string.error_decimal_whole)
        else stringResource(R.string.error_decimal_precision, decimals)
    DecimalProblem.RANGE -> stringResource(R.string.error_request_range)
    DecimalProblem.POSITIVE -> stringResource(R.string.error_request_positive)
    null -> null
}

@Composable
internal fun DecimalField(label: String, input: DecimalInput, value: DecimalValue, onChange: (DecimalInput) -> Unit,
    decimals: Int = 8, modifier: Modifier = Modifier, amountError: String? = null) {
    val locale = walletLocale()
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    Column {
        val message = value.errorMessage(decimals) ?: amountError
        Field(label, input.display(locale), { onChange(DecimalInput.edited(it, locale)) },
            type = if (decimals == 0) KeyboardType.Number else KeyboardType.Decimal, autoCorrect = false,
            modifier = if (message == null) modifier else modifier.semantics { error(message) },
            isError = message != null, onDone = {
                focus.clearFocus()
                keyboard?.hide()
            })
        if (message != null) Text(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
}
