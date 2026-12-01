package org.stem.wallet

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

@Composable
internal fun WalletGlyph(@DrawableRes icon: Int, size: Dp = 20.dp, modifier: Modifier = Modifier,
    color: Color = LocalContentColor.current, description: String? = null) {
    Icon(painterResource(icon), description, modifier.size(size), tint = color)
}
