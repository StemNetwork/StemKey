package org.stem.wallet

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal sealed interface ArtworkContent {
    data class Picture(val bitmap: ImageBitmap) : ArtworkContent
    data class Textual(val text: String, val clipped: Boolean) : ArtworkContent
    data class Unsupported(val mime: String) : ArtworkContent
}

private val coverFormats = listOf("image/png", "image/jpeg", "image/webp")
private val chainImageFormats = coverFormats + listOf("image/gif", "image/bmp")
private const val MAX_CHAIN_BYTES = 512 * 1024
private const val MAX_PICKED_BYTES = 8 * 1024 * 1024

private fun decodeArtwork(bytes: ByteArray, formats: Collection<String>, maximumSide: Int): Bitmap {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    require(bounds.outMimeType in formats) { "Choose a supported image format." }
    require(bounds.outWidth in 1..16_384 && bounds.outHeight in 1..16_384 &&
        bounds.outWidth.toLong() * bounds.outHeight <= 40_000_000) { "Image dimensions are too large." }
    val longest = maxOf(bounds.outWidth, bounds.outHeight)
    val options = BitmapFactory.Options().apply {
        while (longest > maximumSide * maxOf(1, inSampleSize)) inSampleSize = maxOf(1, inSampleSize) * 2
    }
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: error("This image could not be opened.")
}

internal fun readLocalAssetCover(resolver: ContentResolver, uri: Uri, maximumBytes: Int = AssetShowcase.MAX_COVER_BYTES): String {
    val bytes = try {
        val input = resolver.openInputStream(uri) ?: error("This image could not be opened.")
        input.use {
            val saved = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = it.read(buffer)
                if (count < 0) break
                require(saved.size() + count <= MAX_PICKED_BYTES) { "Choose an image smaller than 8 MB." }
                saved.write(buffer, 0, count)
            }
            saved.toByteArray()
        }
    } catch (failure: IOException) {
        throw IllegalStateException("This image could not be opened.", failure)
    } catch (failure: SecurityException) {
        throw IllegalStateException("This image could not be opened.", failure)
    }
    val bitmap = decodeArtwork(bytes, coverFormats, 768)
    try {
        val output = ByteArrayOutputStream()
        for (quality in listOf(82, 65, 48, 35)) {
            output.reset()
            @Suppress("DEPRECATION")
            check(bitmap.compress(Bitmap.CompressFormat.WEBP, quality, output)) { "Couldn’t prepare the cover." }
            if (output.size() <= maximumBytes) {
                return Base64.getEncoder().encodeToString(output.toByteArray())
            }
        }
        error("This image is too detailed for a cover. Choose a smaller image.")
    } finally {
        bitmap.recycle()
    }
}

internal fun decodeLocalAssetCover(cover: String, maximumSide: Int): ArtworkContent.Picture =
    ArtworkContent.Picture(decodeArtwork(Base64.getDecoder().decode(cover), listOf("image/webp"), maximumSide).asImageBitmap())

internal fun readSporeArtwork(value: JSONObject, maximumSide: Int): ArtworkContent {
    val mime = value.getString("mime").substringBefore(';').lowercase()
    if (mime !in chainImageFormats && mime !in setOf("text/plain", "application/json")) {
        return ArtworkContent.Unsupported(mime)
    }
    val text = value.getString("content")
    require(text.startsWith("0x") && text.length in 2..2 + 2 * MAX_CHAIN_BYTES && text.length % 2 == 0) {
        "Invalid collectible content."
    }
    val bytes = text.removePrefix("0x").hexToByteArray()
    return if (mime in chainImageFormats) ArtworkContent.Picture(decodeArtwork(bytes, listOf(mime), maximumSide).asImageBitmap())
    else {
        val decoded = bytes.decodeToString(throwOnInvalidSequence = true)
        ArtworkContent.Textual(decoded.take(16_384), decoded.length > 16_384)
    }
}

private data class ArtworkResult(val content: ArtworkContent? = null, val error: String? = null)

@Composable
private fun rememberArtwork(model: WalletModel, route: SporeRoute, holding: SporeHolding?, cover: String?,
    maximumSide: Int): ArtworkResult {
    var result by remember(model.profile, model.accounts.selectedIndex, route.id, holding?.metadata?.contentHash, cover) {
        mutableStateOf(ArtworkResult())
    }
    LaunchedEffect(model.profile, model.accounts.selectedIndex, route.id, holding?.metadata?.contentHash,
        holding?.stemOwned, cover, maximumSide) {
        if (cover == null && holding == null) return@LaunchedEffect
        try {
            val content = if (cover != null) withContext(Dispatchers.Default) {
                decodeLocalAssetCover(cover, maximumSide)
            } else model.sporeArtwork(route, checkNotNull(holding), maximumSide)
            result = ArtworkResult(content)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            result = ArtworkResult(error = failure.message?.take(120) ?: "The artwork is temporarily unavailable.")
        }
    }
    return result
}

@Composable
internal fun CollectiblePreview(model: WalletModel, route: SporeRoute, holding: SporeHolding?, modifier: Modifier = Modifier,
    thumbnail: Boolean = false) {
    val result = rememberArtwork(model, route, holding, model.assetCover(ShowcaseKind.SPORE, route.id), if (thumbnail) 128 else 420)
    val image = result.content
    val shape = MaterialTheme.shapes.large
    Box(modifier.clip(shape).background(MaterialTheme.colorScheme.surfaceContainerHigh)
        .testTag("wallet-artwork-preview"), contentAlignment = Alignment.Center) {
        when (image) {
            is ArtworkContent.Picture -> Image(image.bitmap, if (thumbnail) null else stringResource(R.string.artwork_for, route.label), Modifier.fillMaxSize(),
                contentScale = ContentScale.Fit)
            else -> if (thumbnail) WalletGlyph(R.drawable.stemkey_ic_image_square, 20.dp,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            else if (image is ArtworkContent.Textual) Text(image.text, Modifier.padding(13.dp), style = MaterialTheme.typography.bodyMedium,
                maxLines = 3, overflow = TextOverflow.Ellipsis)
            else Text(when {
                image is ArtworkContent.Unsupported -> image.mime
                result.error != null -> stringResource(R.string.artwork_unavailable)
                else -> stringResource(R.string.artwork_loading)
            }, Modifier.padding(12.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun SporeDetailArtwork(model: WalletModel, route: SporeRoute, holding: SporeHolding?, open: () -> Unit) {
    val cover = model.assetCover(ShowcaseKind.SPORE, route.id)
    if (holding == null && cover == null) return
    val result = rememberArtwork(model, route, holding, cover, 420)
    Column(Modifier.fillMaxWidth().testTag("wallet-spore-artwork"), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        val ink = MaterialTheme.colorScheme.onSurfaceVariant
        when (val art = result.content) {
            is ArtworkContent.Picture -> {
                Column(Modifier.fillMaxWidth().testTag("wallet-spore-artwork-image").clip(MaterialTheme.shapes.large)
                    .clickable(role = Role.Button, onClick = open)) {
                    Image(art.bitmap, null, Modifier.fillMaxWidth().height(168.dp).clip(MaterialTheme.shapes.large)
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh), contentScale = ContentScale.Fit)
                    Row(Modifier.heightIn(min = 48.dp).padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val accent = MaterialTheme.colorScheme.primary
                        WalletGlyph(R.drawable.stemkey_ic_image_square, 18.dp, color = accent)
                        Text(stringResource(R.string.artwork_view), color = accent, style = MaterialTheme.typography.labelLarge)
                    }
                }
                return@Column
            }
            is ArtworkContent.Textual -> Text(art.text, Modifier.testTag("wallet-spore-artwork-text"),
                style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            is ArtworkContent.Unsupported -> Text(stringResource(R.string.spore_artwork_format, art.mime), color = ink,
                style = MaterialTheme.typography.bodySmall)
            null -> Text(stringResource(if (result.error == null) R.string.artwork_loading else R.string.artwork_unavailable), color = ink,
                style = MaterialTheme.typography.bodySmall)
        }
        WalletTextButton(onClick = open, icon = R.drawable.stemkey_ic_image_square) { Text(stringResource(R.string.artwork_view)) }
    }
}

@Composable
internal fun SporeArtworkControls(model: WalletModel, route: SporeRoute, holding: SporeHolding?) {
    val pin = route.id in model.pinnedAssets(ShowcaseKind.SPORE)
    WalletTextButton(onClick = { model.toggleAssetPin(ShowcaseKind.SPORE, route.id) },
        icon = if (pin) R.drawable.stemkey_ic_push_pin_slash else R.drawable.stemkey_ic_push_pin,
        enabled = !model.busy && (pin || holding?.ckbOwned == true || holding?.stemOwned == true)) {
        Text(stringResource(if (pin) R.string.spore_unpin_from_showcase else R.string.spore_pin_to_showcase))
    }
    AssetCoverControls(model, ShowcaseKind.SPORE, route.id, model.assetCover(ShowcaseKind.SPORE, route.id))
    Alert(model.showcaseIssue ?: model.error)
}

@Composable
internal fun AssetCoverControls(model: WalletModel, kind: ShowcaseKind, id: String, cover: String?) {
    val source = model.assetCoverScope()
    var pickerScope by rememberSaveable(kind, id) { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { result ->
        val requestedScope = pickerScope
        pickerScope = null
        if (result != null && requestedScope != null && requestedScope == model.assetCoverScope()) {
            model.setAssetCover(kind, id, result, requestedScope)
        }
    }
    val enabled = !model.busy && model.showcaseIssue == null && source != null
    DetailsDisclosure(stringResource(R.string.spore_artwork_options)) {
        Text(stringResource(R.string.local_cover_device_hint), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        WalletTextButton(onClick = {
            pickerScope = checkNotNull(source)
            picker.launch(coverFormats.toTypedArray())
        }, enabled = enabled, icon = R.drawable.stemkey_ic_image_square) {
            Text(stringResource(if (cover == null) R.string.spore_choose_cover else R.string.spore_change_cover))
        }
        if (cover != null) WalletTextButton(
            onClick = { model.setAssetCover(kind, id, null, checkNotNull(source)) },
            enabled = enabled) { Text(stringResource(R.string.spore_remove_cover)) }
    }
}

@Composable
internal fun ArtworkSourcePicker(local: Boolean, selectLocal: (Boolean) -> Unit, onChainAvailable: Boolean = true) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        WalletFilterChip(local, { selectLocal(true) }, { Text(stringResource(R.string.spore_local_cover)) })
        WalletFilterChip(!local, { selectLocal(false) }, { Text(stringResource(R.string.spore_on_chain_artwork)) }, enabled = onChainAvailable)
    }
}

@Composable
internal fun ArtworkDialog(dismiss: () -> Unit, content: @Composable () -> Unit) {
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        val dark = LocalDarkWallet.current
        SideEffect {
            if (window != null) WindowCompat.getInsetsController(window, window.decorView).apply {
                isAppearanceLightStatusBars = !dark
                isAppearanceLightNavigationBars = !dark
            }
        }
        Surface(Modifier.fillMaxSize().testTag("wallet-artwork-viewer"), color = MaterialTheme.colorScheme.background, content = content)
    }
}

@Composable
internal fun SporeArtworkViewer(model: WalletModel, route: SporeRoute, holding: SporeHolding?, dismiss: () -> Unit) {
    val cover = model.assetCover(ShowcaseKind.SPORE, route.id)
    var local by rememberSaveable(route.id, cover) { mutableStateOf(cover != null) }
    val result = rememberArtwork(model, route, holding, cover.takeIf { local }, 1600)
    val art = result.content
    ArtworkDialog(dismiss) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(route.label, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                WalletTextButton(onClick = dismiss, icon = R.drawable.stemkey_ic_x) { Text(stringResource(R.string.wallet_close_picker)) }
            }
            if (cover != null) ArtworkSourcePicker(local, { local = it }, onChainAvailable = holding != null)
            else Text(stringResource(R.string.spore_on_chain_artwork), color = MaterialTheme.colorScheme.onSurfaceVariant)
            when (art) {
                is ArtworkContent.Picture -> ZoomableArtwork(art.bitmap, route.label, Modifier.weight(1f))
                is ArtworkContent.Textual -> {
                    Box(Modifier.weight(1f).fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer,
                        MaterialTheme.shapes.large).verticalScroll(rememberScrollState()).padding(18.dp)) {
                        SelectionContainer { Text(art.text, style = MaterialTheme.typography.bodyLarge) }
                    }
                    if (art.clipped) Text(stringResource(R.string.spore_artwork_truncated), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                is ArtworkContent.Unsupported -> Text(stringResource(R.string.spore_artwork_format, art.mime), color = MaterialTheme.colorScheme.onSurfaceVariant)
                null -> if (result.error == null) Text(stringResource(R.string.artwork_loading)) else Alert(stringResource(R.string.artwork_open_error))
            }
        }
    }
}

@Composable
internal fun ZoomableArtwork(bitmap: ImageBitmap, label: String, modifier: Modifier = Modifier) {
    var scale by remember(bitmap) { mutableFloatStateOf(1f) }
    var offset by remember(bitmap) { mutableStateOf(Offset.Zero) }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().clipToBounds(), contentAlignment = Alignment.Center) {
            val density = LocalDensity.current
            val width = with(density) { maxWidth.toPx() }
            val height = with(density) { maxHeight.toPx() }
            val fit = minOf(width / bitmap.width, height / bitmap.height)
            fun transform(newScale: Float, pan: Offset) {
                scale = newScale.coerceIn(1f, 4f)
                val x = (bitmap.width * fit * scale - width).coerceAtLeast(0f) / 2
                val y = (bitmap.height * fit * scale - height).coerceAtLeast(0f) / 2
                offset = Offset(pan.x.coerceIn(-x, x), pan.y.coerceIn(-y, y))
            }
            Image(bitmap, stringResource(R.string.artwork_for, label), Modifier.fillMaxSize().pointerInput(bitmap, width, height) {
                detectTransformGestures { _, pan, zoom, _ -> transform(scale * zoom, offset + pan) }
            }.graphicsLayer {
                scaleX = scale
                scaleY = scale
                translationX = offset.x
                translationY = offset.y
            }, contentScale = ContentScale.Fit)
        }
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            WalletTextButton(onClick = { scale = (scale - 1f).coerceAtLeast(1f); offset = Offset.Zero }, enabled = scale > 1f,
                icon = R.drawable.stemkey_ic_magnifying_glass_minus) {
                Text(stringResource(R.string.artwork_zoom_out))
            }
            WalletTextButton(onClick = { scale = 1f; offset = Offset.Zero }, enabled = scale > 1f) { Text(stringResource(R.string.artwork_zoom_reset)) }
            WalletTextButton(onClick = { scale = (scale + 1f).coerceAtMost(4f); offset = Offset.Zero }, enabled = scale < 4f,
                icon = R.drawable.stemkey_ic_magnifying_glass_plus) {
                Text(stringResource(R.string.artwork_zoom_in))
            }
        }
    }
}
