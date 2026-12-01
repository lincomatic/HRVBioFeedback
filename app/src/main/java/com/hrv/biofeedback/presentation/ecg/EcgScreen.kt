package com.hrv.biofeedback.presentation.ecg

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hrv.biofeedback.data.ble.SessionForegroundService
import com.hrv.biofeedback.domain.ecg.EcgAcquisitionState
import com.hrv.biofeedback.domain.ecg.EcgPlotState
import com.hrv.biofeedback.domain.ecg.EcgRecordingState
import com.hrv.biofeedback.domain.ecg.EcgViewportPlanner
import com.hrv.biofeedback.domain.model.ConnectionState
import com.hrv.biofeedback.presentation.common.EcgChart
import kotlinx.coroutines.delay

@Composable
@OptIn(ExperimentalMaterial3Api::class)
fun EcgScreen(
    onBack: () -> Unit,
    onNavigateToDevice: () -> Unit,
    viewModel: EcgViewModel = hiltViewModel()
) {
    val context = LocalContext.current
    val connectionState by viewModel.connectionState.collectAsStateWithLifecycle()
    val sessionState by viewModel.sessionState.collectAsStateWithLifecycle()
    val snapshot by viewModel.snapshot.collectAsStateWithLifecycle()
    val plotViewport by viewModel.viewport.collectAsStateWithLifecycle()
    val viewportPlanner = remember { EcgViewportPlanner() }
    val configuration = LocalConfiguration.current
    val isLandscape =
        configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    val isConnected = connectionState is ConnectionState.Connected
    val acquisitionStreaming = sessionState.acquisition is EcgAcquisitionState.Streaming
    val plottingLive = acquisitionStreaming && sessionState.plot != EcgPlotState.PAUSED
    val nowEpochMillis by rememberTickingEpochMillis()
    val hrPulseVisible =
        sessionState.lastHrPacketEpochMillis?.let { nowEpochMillis - it <= HR_PULSE_VISIBLE_MS } == true
    val ecgStreamAlive =
        acquisitionStreaming &&
            (sessionState.lastEcgPacketEpochMillis?.let {
                nowEpochMillis - it <= ECG_LIVE_TIMEOUT_MS
            } == true)
    val storagePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            viewModel.toggleRecording()
        }
    }

    LaunchedEffect(isLandscape) {
        viewportPlanner.setOrientation(isLandscape)
    }

    LaunchedEffect(sessionState.plot, sessionState.acquisition, snapshot) {
        if (plottingLive) {
            if (sessionState.plot == EcgPlotState.STOPPED) {
                viewModel.resumePlot()
            }
            viewModel.updateViewport(
                viewportPlanner.liveViewport(
                    snapshot,
                    sessionState.heartRateBpm,
                    sessionState.latestRrIntervalMs
                )
            )
        } else {
            viewModel.updateViewport(
                viewportPlanner.beginInspection(snapshot)
            )
        }
    }

    DisposableEffect(isConnected) {
        if (isConnected) {
            startEcgForegroundService(context)
            viewModel.start()
        }
        onDispose {
            // Acquisition and recording deliberately remain owned by the singleton
            // service/coordinator until Stop or process shutdown.
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("ECG") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back"
                        )
                    }
                },
                actions = {
                    val statusLabel = if (ecgStreamAlive) "LIVE" else "STOPPED"
                    val statusColor = if (ecgStreamAlive) Color(0xFF64DB9B) else Color(0xFFB8878D)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(end = 16.dp)
                    ) {
                        if (hrPulseVisible) {
                            Icon(
                                imageVector = Icons.Filled.Favorite,
                                contentDescription = "HR pulse",
                                tint = Color(0xFFE5394F),
                                modifier = Modifier.width(13.2.dp).height(13.2.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                        }
                        Text(
                            text = statusLabel,
                            color = statusColor,
                            style = MaterialTheme.typography.labelLarge
                        )
                    }
                }
            )
        }
    ) { padding ->
        val onRecordAction = {
            val needsLegacyStoragePermission =
                Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
                    sessionState.recording !is EcgRecordingState.Recording
            if (!needsLegacyStoragePermission) {
                viewModel.toggleRecording()
            } else {
                val hasStoragePermission = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
                ) == PackageManager.PERMISSION_GRANTED
                if (hasStoragePermission) {
                    viewModel.toggleRecording()
                } else {
                    storagePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                }
            }
        }
        val onPauseResumeAction = {
            if (!acquisitionStreaming) {
                if (isConnected) {
                    viewportPlanner.reset()
                    startEcgForegroundService(context)
                    viewModel.start()
                    viewModel.updateViewport(
                        viewportPlanner.liveViewport(
                            snapshot,
                            sessionState.heartRateBpm,
                            sessionState.latestRrIntervalMs
                        )
                    )
                }
            } else {
                if (sessionState.plot == EcgPlotState.PAUSED) {
                    viewportPlanner.reset()
                    viewModel.resumePlot()
                    viewModel.updateViewport(
                        viewportPlanner.liveViewport(
                            snapshot,
                            sessionState.heartRateBpm,
                            sessionState.latestRrIntervalMs
                        )
                    )
                } else {
                    viewModel.pausePlot()
                }
            }
        }

        if (isLandscape) {
            LandscapeEcgContent(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                sessionState = sessionState,
                snapshot = snapshot,
                viewport = plotViewport,
                onPauseResume = onPauseResumeAction,
                onStop = {
                    viewModel.stop()
                    stopEcgForegroundService(context)
                },
                onRecord = onRecordAction,
                onGestureStart = viewModel::pauseFromGesture,
                onPan = { pixels ->
                    val density = 1f
                    val viewportDuration = plotViewport.durationNanos
                    val delta = (-pixels / 1000f * density *
                        viewportDuration).toLong()
                    viewModel.updateViewport(
                        viewportPlanner.panBy(delta, snapshot)
                    )
                },
                onPinch = { scale, anchor ->
                    viewModel.updateViewport(
                        viewportPlanner.pinchZoom(scale, anchor, snapshot)
                    )
                },
                isConnected = isConnected,
                plottingLive = plottingLive,
                onConnectSensor = onNavigateToDevice
            )
        } else {
            PortraitEcgContent(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                sessionState = sessionState,
                snapshot = snapshot,
                viewport = plotViewport,
                onPauseResume = onPauseResumeAction,
                onStop = {
                    viewModel.stop()
                    stopEcgForegroundService(context)
                },
                onRecord = onRecordAction,
                onGestureStart = viewModel::pauseFromGesture,
                onPan = { pixels ->
                    val viewportDuration = plotViewport.durationNanos
                    val delta = (-pixels / 1000f * viewportDuration).toLong()
                    viewModel.updateViewport(
                        viewportPlanner.panBy(delta, snapshot)
                    )
                },
                onPinch = { scale, anchor ->
                    viewModel.updateViewport(
                        viewportPlanner.pinchZoom(scale, anchor, snapshot)
                    )
                },
                isConnected = isConnected,
                plottingLive = plottingLive,
                onConnectSensor = onNavigateToDevice
            )
        }
    }
}

@Composable
private fun PortraitEcgContent(
    modifier: Modifier,
    sessionState: com.hrv.biofeedback.domain.ecg.EcgSessionState,
    snapshot: com.hrv.biofeedback.domain.ecg.EcgBufferSnapshot,
    viewport: com.hrv.biofeedback.domain.ecg.EcgViewport,
    onPauseResume: () -> Unit,
    onStop: () -> Unit,
    onRecord: () -> Unit,
    onGestureStart: () -> Unit,
    onPan: (Float) -> Unit,
    onPinch: (Float, Float) -> Unit,
    isConnected: Boolean,
    plottingLive: Boolean,
    onConnectSensor: () -> Unit
) {
    Column(
        modifier = modifier
            .background(Color(0xFF121920))
            .padding(12.dp)
    ) {
        EcgChart(
            snapshot = snapshot,
            viewport = viewport,
            heartRateBpm = sessionState.heartRateBpm,
            isLive = plottingLive,
            onGestureStart = onGestureStart,
            onHorizontalPan = onPan,
            onPinch = onPinch,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .background(Color(0xFFF4FAFB))
        )

        Spacer(modifier = Modifier.height(12.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val pauseButtonShowsResume = !plottingLive
            EcgControl(
                label = if (pauseButtonShowsResume) "Resume" else "Pause",
                icon = if (pauseButtonShowsResume)
                    Icons.Filled.PlayArrow else Icons.Filled.Pause,
                color = Color(0xFF1B3E52),
                modifier = Modifier.weight(1f),
                onClick = onPauseResume,
                enabled = isConnected
            )
            EcgControl(
                label = "Stop",
                icon = Icons.Filled.Stop,
                color = Color(0xFF46262D),
                modifier = Modifier.weight(1f),
                onClick = onStop,
                enabled = isConnected
            )
            EcgControl(
                label = if (sessionState.recording is EcgRecordingState.Recording)
                    "Stop Rec" else "Record",
                icon = Icons.Filled.FiberManualRecord,
                color = Color(0xFF183F34),
                iconTint = if (sessionState.recording is EcgRecordingState.Recording) {
                    Color(0xFF64DB9B)
                } else {
                    Color(0xFFE5394F)
                },
                modifier = Modifier.weight(1f),
                onClick = onRecord,
                enabled = isConnected &&
                    sessionState.acquisition !is EcgAcquisitionState.Stopped
            )
        }

        Spacer(modifier = Modifier.height(8.dp))
        if (!isConnected) {
            Button(onClick = onConnectSensor) { Text("Connect sensor first") }
            Spacer(modifier = Modifier.height(8.dp))
        }
        EcgInfoText(sessionState)
    }
}

@Composable
private fun LandscapeEcgContent(
    modifier: Modifier,
    sessionState: com.hrv.biofeedback.domain.ecg.EcgSessionState,
    snapshot: com.hrv.biofeedback.domain.ecg.EcgBufferSnapshot,
    viewport: com.hrv.biofeedback.domain.ecg.EcgViewport,
    onPauseResume: () -> Unit,
    onStop: () -> Unit,
    onRecord: () -> Unit,
    onGestureStart: () -> Unit,
    onPan: (Float) -> Unit,
    onPinch: (Float, Float) -> Unit,
    isConnected: Boolean,
    plottingLive: Boolean,
    onConnectSensor: () -> Unit
) {
    Row(
        modifier = modifier
            .background(Color(0xFF121920))
            .padding(12.dp)
    ) {
        Column(
            modifier = Modifier.width(180.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val pauseButtonShowsResume = !plottingLive
            EcgControl(
                label = if (pauseButtonShowsResume) "Resume" else "Pause",
                icon = if (pauseButtonShowsResume)
                    Icons.Filled.PlayArrow else Icons.Filled.Pause,
                color = Color(0xFF1B3E52),
                modifier = Modifier.fillMaxWidth(),
                onClick = onPauseResume,
                enabled = isConnected
            )
            EcgControl(
                label = "Stop",
                icon = Icons.Filled.Stop,
                color = Color(0xFF46262D),
                modifier = Modifier.fillMaxWidth(),
                onClick = onStop,
                enabled = isConnected
            )
            EcgControl(
                label = if (sessionState.recording is EcgRecordingState.Recording)
                    "Stop Rec" else "Record",
                icon = Icons.Filled.FiberManualRecord,
                color = Color(0xFF183F34),
                iconTint = if (sessionState.recording is EcgRecordingState.Recording) {
                    Color(0xFF64DB9B)
                } else {
                    Color(0xFFE5394F)
                },
                modifier = Modifier.fillMaxWidth(),
                onClick = onRecord,
                enabled = isConnected &&
                    sessionState.acquisition !is EcgAcquisitionState.Stopped
            )
            if (!isConnected) {
                Button(onClick = onConnectSensor) { Text("Connect sensor first") }
            }
            EcgInfoText(sessionState)
        }

        Spacer(modifier = Modifier.width(12.dp))

        EcgChart(
            snapshot = snapshot,
            viewport = viewport,
            heartRateBpm = sessionState.heartRateBpm,
            isLive = plottingLive,
            onGestureStart = onGestureStart,
            onHorizontalPan = onPan,
            onPinch = onPinch,
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .background(Color(0xFFF4FAFB))
        )
    }
}

@Composable
private fun EcgControl(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    color: Color,
    iconTint: Color = Color.White,
    modifier: Modifier,
    onClick: () -> Unit,
    enabled: Boolean = true
) {
    Button(
        onClick = onClick,
        modifier = modifier.height(72.dp),
        enabled = enabled,
        colors = ButtonDefaults.buttonColors(
            containerColor = color,
            contentColor = Color.White,
            disabledContainerColor = color,
            disabledContentColor = Color.White.copy(alpha = 0.75f)
        )
    ) {
        Icon(icon, contentDescription = label, tint = iconTint)
        Spacer(modifier = Modifier.width(8.dp))
        Text(label)
    }
}

@Composable
private fun EcgInfoText(sessionState: com.hrv.biofeedback.domain.ecg.EcgSessionState) {
    val recordingState = sessionState.recording as? EcgRecordingState.Recording
    val recordingElapsedSeconds = recordingState?.let {
        recordingElapsedSeconds(it.startedAtEpochMillis)
    }
    val recording = recordingState != null
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "130 samples/sec",
            style = MaterialTheme.typography.labelMedium,
            color = Color(0xFFE8EDF2)
        )
        Text(
            text = if (recording) {
                "Buffer: 60 seconds • Recording ${formatRecordingDuration(recordingElapsedSeconds ?: 0L)}"
            } else {
                "Buffer: 60 seconds"
            },
            style = MaterialTheme.typography.labelSmall,
            color = if (recording) Color(0xFF64DB9B) else Color(0xFF8F9CA8)
        )
        val warningText = sessionState.streamWarning
            ?: (sessionState.acquisition as? EcgAcquisitionState.Error)?.message
        if (warningText != null) {
            Text(
                text = warningText,
                style = MaterialTheme.typography.labelSmall,
                color = Color(0xFFE57373)
            )
        }
    }
}

@Composable
private fun recordingElapsedSeconds(startedAtEpochMillis: Long): Long {
    val nowMillis by produceState(
        initialValue = System.currentTimeMillis(),
        key1 = startedAtEpochMillis
    ) {
        while (true) {
            value = System.currentTimeMillis()
            delay(1_000L)
        }
    }
    return ((nowMillis - startedAtEpochMillis).coerceAtLeast(0L)) / 1_000L
}

private fun formatRecordingDuration(seconds: Long): String {
    val hours = seconds / 3600
    val minutes = (seconds % 3600) / 60
    val secs = seconds % 60
    return String.format("%02d:%02d:%02d", hours, minutes, secs)
}

@Composable
private fun rememberTickingEpochMillis(): androidx.compose.runtime.State<Long> {
    return produceState(initialValue = System.currentTimeMillis()) {
        while (true) {
            value = System.currentTimeMillis()
            delay(100L)
        }
    }
}

private const val HR_PULSE_VISIBLE_MS = 500L
private const val ECG_LIVE_TIMEOUT_MS = 1_000L

private fun startEcgForegroundService(context: Context) {
    val intent = Intent(context, SessionForegroundService::class.java).apply {
        action = SessionForegroundService.ACTION_START_ECG
    }
    context.startForegroundService(intent)
}

private fun stopEcgForegroundService(context: Context) {
    val intent = Intent(context, SessionForegroundService::class.java).apply {
        action = SessionForegroundService.ACTION_STOP_ECG
    }
    context.startService(intent)
}
