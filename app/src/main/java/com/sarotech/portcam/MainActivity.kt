package com.sarotech.portcam

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                PortCamApp()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PortCamApp() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val engine = remember { PortraitEngine(context) }

    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasCameraPermission = granted
    }

    LaunchedEffect(Unit) {
        if (!hasCameraPermission) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    var settings by remember { mutableStateOf(PortraitSettings()) }
    var showSettings by remember { mutableStateOf(false) }
    var isProcessing by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf("Ready • ZEISS Portrait") }

    val imageCapture = remember {
        ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .build()
    }
    var cameraControl by remember { mutableStateOf<androidx.camera.core.CameraControl?>(null) }

    LaunchedEffect(settings.zoomLevel, cameraControl) {
        cameraControl?.setZoomRatio(settings.zoomLevel)
    }

    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        if (hasCameraPermission) {
            AndroidView(
                factory = { ctx ->
                    val previewView = PreviewView(ctx).apply {
                        scaleType = PreviewView.ScaleType.FILL_CENTER
                    }
                    val providerFuture = ProcessCameraProvider.getInstance(ctx)
                    providerFuture.addListener({
                        val provider = providerFuture.get()
                        val preview = Preview.Builder().build().also {
                            it.setSurfaceProvider(previewView.surfaceProvider)
                        }
                        val selector = CameraSelector.DEFAULT_BACK_CAMERA
                        try {
                            provider.unbindAll()
                            val camera = provider.bindToLifecycle(
                                lifecycleOwner,
                                selector,
                                preview,
                                imageCapture
                            )
                            cameraControl = camera.cameraControl
                            camera.cameraControl.setZoomRatio(settings.zoomLevel)
                        } catch (_: Exception) {
                            statusText = "Camera bind error"
                        }
                    }, ContextCompat.getMainExecutor(ctx))
                    previewView
                },
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Column(
                modifier = Modifier.align(Alignment.Center).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("Camera permission is required", color = Color.White, style = TextStyle(fontSize = 15.sp))
                Spacer(Modifier.height(12.dp))
                Button(onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) }) {
                    Text("Grant Camera Permission")
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = "PORTCAM  f/${String.format("%.1f", settings.apertureFStop)}",
                    color = Color.White,
                    style = TextStyle(fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                )
                Text(
                    text = statusText,
                    color = Color.LightGray,
                    style = TextStyle(fontSize = 12.sp)
                )
            }
            IconButton(
                onClick = { showSettings = true },
                enabled = !isProcessing
            ) {
                Icon(Icons.Default.Settings, contentDescription = "Settings", tint = Color.White)
            }
        }

        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(bottom = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            if (isProcessing) {
                CircularProgressIndicator(color = Color.White, modifier = Modifier.size(28.dp))
                Spacer(Modifier.height(8.dp))
                Text("Rendering Portrait...", color = Color.White, style = TextStyle(fontSize = 12.sp))
                Spacer(Modifier.height(12.dp))
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    enabled = !isProcessing,
                    onClick = {
                        val nextZoom = when (settings.zoomLevel) {
                            1f -> 2f
                            2f -> 3f
                            else -> 1f
                        }
                        settings = settings.copy(zoomLevel = nextZoom)
                    }
                ) {
                    Text("${settings.zoomLevel.toInt()}x", color = Color(0xFFFFD54F))
                }

                Button(
                    enabled = hasCameraPermission && !isProcessing,
                    onClick = {
                        isProcessing = true
                        statusText = "Capturing..."
                        imageCapture.takePicture(
                            ContextCompat.getMainExecutor(context),
                            object : ImageCapture.OnImageCapturedCallback() {
                                override fun onCaptureSuccess(image: ImageProxy) {
                                    scope.launch {
                                        try {
                                            val rawBmp = imageProxyToBitmap(image)
                                            val rotBmp = engine.rotateBitmap(
                                                rawBmp,
                                                image.imageInfo.rotationDegrees
                                            )
                                            if (rotBmp !== rawBmp) rawBmp.recycle()

                                            statusText = "Running BiRefNet + DA3..."
                                            val rendered = engine.processPortrait(rotBmp, settings)

                                            val stamp = "PORTCAM_${System.currentTimeMillis()}"
                                            val savedPortrait = engine.saveBitmapToGallery(
                                                rendered.portraitBitmap,
                                                stamp
                                            )
                                            if (settings.saveOriginalPhoto) {
                                                engine.saveBitmapToGallery(
                                                    rendered.originalBitmap,
                                                    "${stamp}_RAW"
                                                )
                                            }

                                            rendered.portraitBitmap.recycle()
                                            if (rendered.originalBitmap !== rotBmp) {
                                                rendered.originalBitmap.recycle()
                                            }
                                            rotBmp.recycle()

                                            statusText = if (savedPortrait) {
                                                "Saved • ${rendered.statusNote}"
                                            } else {
                                                "Save failed"
                                            }
                                        } catch (e: Exception) {
                                            statusText = "Error: ${e.message?.take(30) ?: "failed"}"
                                        } finally {
                                            image.close()
                                            isProcessing = false
                                        }
                                    }
                                }

                                override fun onError(exception: ImageCaptureException) {
                                    statusText = "Capture failed"
                                    isProcessing = false
                                }
                            }
                        )
                    },
                    modifier = Modifier.size(72.dp),
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(containerColor = Color.White)
                ) {}

                TextButton(
                    enabled = !isProcessing,
                    onClick = {
                        val all = BokehStyle.entries
                        val next = all[(settings.bokehStyle.ordinal + 1) % all.size]
                        settings = settings.copy(bokehStyle = next)
                    }
                ) {
                    Text(settings.bokehStyle.label.substringBefore(" "), color = Color.White)
                }
            }
        }

        if (showSettings) {
            ModalBottomSheet(onDismissRequest = { showSettings = false }) {
                Column(modifier = Modifier.padding(20.dp).fillMaxWidth()) {
                    Text("PORTCAM Settings", style = TextStyle(fontSize = 20.sp, fontWeight = FontWeight.Bold))
                    Spacer(Modifier.height(14.dp))

                    Text("Aperture: f/${String.format("%.2f", settings.apertureFStop)}")
                    Slider(
                        value = settings.apertureFStop,
                        onValueChange = { settings = settings.copy(apertureFStop = it) },
                        valueRange = 0.95f..16f
                    )

                    Text("Highlight Boost: ${(settings.highlightBoost * 100).toInt()}%")
                    Slider(
                        value = settings.highlightBoost,
                        onValueChange = { settings = settings.copy(highlightBoost = it) }
                    )

                    Text("Skin Tone Warmth: ${(settings.skinToneWarmth * 100).toInt()}%")
                    Slider(
                        value = settings.skinToneWarmth,
                        onValueChange = { settings = settings.copy(skinToneWarmth = it) }
                    )

                    Text("Edge Feathering: ${(settings.edgeFeathering * 100).toInt()}%")
                    Slider(
                        value = settings.edgeFeathering,
                        onValueChange = { settings = settings.copy(edgeFeathering = it) }
                    )

                    Spacer(Modifier.height(8.dp))
                    Text("Model Resolution (${settings.quality.label})", style = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.Medium))
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        ProcessingQuality.entries.forEach { q ->
                            FilterChip(
                                selected = settings.quality == q,
                                onClick = { settings = settings.copy(quality = q) },
                                label = { Text("${q.inputSize}px") }
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Save Unblurred Original")
                        Switch(
                            checked = settings.saveOriginalPhoto,
                            onCheckedChange = { settings = settings.copy(saveOriginalPhoto = it) }
                        )
                    }
                    Spacer(Modifier.height(20.dp))
                }
            }
        }
    }
}

private fun imageProxyToBitmap(image: ImageProxy): Bitmap {
    val buffer = image.planes[0].buffer
    val bytes = ByteArray(buffer.remaining())
    buffer.get(bytes)
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        ?: Bitmap.createBitmap(image.width, image.height, Bitmap.Config.ARGB_8888)
}
