package org.stem.wallet

import android.Manifest
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal enum class QrScanTarget(@get:StringRes val instructions: Int, @get:StringRes val framing: Int) {
    PAYMENT(R.string.qr_scan_payment, R.string.qr_frame_payment),
    ADDRESS(R.string.qr_scan_address, R.string.qr_frame_address),
    TRANSFER(R.string.qr_scan_transfer, R.string.qr_frame_transfer),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ScanQrSheet(onDismiss: () -> Unit, onRead: (String) -> Unit, target: QrScanTarget = QrScanTarget.PAYMENT) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var cameraOpen by remember { mutableStateOf(false) }
    var reading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) cameraOpen = true
        else error = R.string.qr_camera_unavailable
    }
    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            reading = true
            error = null
            try {
                val decoded = withContext(Dispatchers.IO) {
                    val stream = context.contentResolver.openInputStream(uri) ?: throw WalletQrImageError(R.string.qr_image_open_error)
                    stream.use(WalletQr::fromImage)
                }
                onRead(decoded)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: WalletQrImageError) {
                error = failure.label
            } catch (_: Exception) {
                error = R.string.qr_image_error
            } finally {
                reading = false
            }
        }
    }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.qr_scan_title), Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
                WalletTextButton(onClick = onDismiss, icon = R.drawable.stemkey_ic_x) {
                    Text(stringResource(R.string.wallet_close_picker))
                }
            }
            if (cameraOpen) {
                CameraQrPreview(onRead = onRead, onFailure = {
                    cameraOpen = false
                    error = R.string.qr_camera_error
                })
                Text(stringResource(target.framing), style = MaterialTheme.typography.bodyMedium)
                Secondary(stringResource(R.string.qr_stop_camera)) { cameraOpen = false }
            } else {
                Text(stringResource(target.instructions), style = MaterialTheme.typography.bodyMedium)
                Primary(stringResource(R.string.qr_use_camera), !reading, R.drawable.stemkey_ic_scan) {
                    error = null
                    if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                        cameraOpen = true
                    } else permission.launch(Manifest.permission.CAMERA)
                }
            }
            Secondary(stringResource(if (reading) R.string.qr_image_reading else R.string.qr_image_choose), !reading,
                R.drawable.stemkey_ic_file_arrow_up) {
                cameraOpen = false
                gallery.launch(arrayOf("image/*"))
            }
            Alert(error?.let { stringResource(it) })
        }
    }
}

@Composable
private fun CameraQrPreview(onRead: (String) -> Unit, onFailure: () -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current
    val cameraLabel = stringResource(R.string.qr_camera_preview)
    val read by rememberUpdatedState(onRead)
    val failed by rememberUpdatedState(onFailure)
    val previewView = remember(context) {
        PreviewView(context).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FIT_CENTER
        }
    }
    DisposableEffect(previewView, lifecycle) {
        val active = AtomicBoolean(true)
        val decoded = AtomicBoolean(false)
        val worker = Executors.newSingleThreadExecutor()
        val main = ContextCompat.getMainExecutor(context)
        val ready = ProcessCameraProvider.getInstance(context)
        val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
        val analysis = ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
        var lastFrame = 0L
        analysis.setAnalyzer(worker) { image ->
            try {
                val now = SystemClock.elapsedRealtime()
                if (active.get() && !decoded.get() && now - lastFrame >= 100) {
                    lastFrame = now
                    val value = image.readQr()
                    if (value != null && decoded.compareAndSet(false, true)) main.execute {
                        if (active.get()) read(value)
                    }
                }
            } finally {
                image.close()
            }
        }
        ready.addListener({
            if (active.get()) {
                try {
                    val camera = ready.get()
                    val selector = if (camera.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) CameraSelector.DEFAULT_BACK_CAMERA
                        else CameraSelector.DEFAULT_FRONT_CAMERA
                    camera.bindToLifecycle(lifecycle, selector, preview, analysis)
                } catch (_: Exception) {
                    failed()
                }
            }
        }, main)
        onDispose {
            active.set(false)
            analysis.clearAnalyzer()
            if (ready.isDone) runCatching { ready.get().unbind(preview, analysis) }
            worker.shutdown()
        }
    }
    Box(Modifier.fillMaxWidth().aspectRatio(1.3f).clip(RoundedCornerShape(14.dp)), contentAlignment = Alignment.Center) {
        AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize().semantics { contentDescription = cameraLabel })
        Box(Modifier.fillMaxHeight(0.8f).aspectRatio(1f)
            .border(2.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(12.dp)))
    }
}

private fun ImageProxy.readQr(): String? {
    val luminance = planes.firstOrNull() ?: return null
    val source = luminance.buffer.duplicate()
    val bounds = cropRect
    val x = bounds.left
    val y = bounds.top
    val width = bounds.width()
    val height = bounds.height()
    if (width <= 0 || height <= 0) return null
    val rowStride = luminance.rowStride
    val pixelStride = luminance.pixelStride
    val offset = source.position() + y * rowStride + x * pixelStride
    val lastByte = offset + (height - 1) * rowStride + (width - 1) * pixelStride
    if (offset < 0 || lastByte >= source.limit()) return null
    val pixels = ByteArray(width * height)
    for (row in 0 until height) {
        val start = offset + row * rowStride
        if (pixelStride == 1) {
            source.position(start)
            source.get(pixels, row * width, width)
        } else {
            for (col in 0 until width) pixels[row * width + col] = source[start + col * pixelStride]
        }
    }
    return WalletQr.fromCamera(pixels, width, height)
}
