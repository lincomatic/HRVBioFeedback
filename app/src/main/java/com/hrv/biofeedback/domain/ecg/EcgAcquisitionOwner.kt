package com.hrv.biofeedback.domain.ecg

import com.hrv.biofeedback.domain.model.ConnectionState
import com.hrv.biofeedback.domain.repository.HrDataSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.timeout
import kotlinx.coroutines.launch
import java.io.File
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds
import kotlin.math.min

class EcgAcquisitionOwner(
    private val hrDataSource: HrDataSource,
    scope: CoroutineScope? = null,
    recordingDirectory: File? = null
) {
    private val ownerScope = scope ?: CoroutineScope(SupervisorJob())
    private val ownsScope = scope == null
    private val buffer = EcgCircularBuffer()

    private val _sessionState = MutableStateFlow(EcgSessionState())
    val sessionState: StateFlow<EcgSessionState> = _sessionState.asStateFlow()

    private val _snapshot = MutableStateFlow(buffer.snapshot())
    val snapshot: StateFlow<EcgBufferSnapshot> = _snapshot.asStateFlow()

    private var ecgJob: Job? = null
    private var hrJob: Job? = null
    private var connectionJob: Job? = null
    private var hrRestartJob: Job? = null
    private var ecgRestartJob: Job? = null
    private var isStarted = false
    private var firstEcgSampleInSubscription = true
    private var hrRestartAttempt = 0
    private var ecgRestartAttempt = 0
    private var streamRestartNeededAfterReconnect = false
    private var recordingWriter: EcgRecordingFileWriter? =
        recordingDirectory?.let(::EcgRecordingFileWriter)

    fun start() {
        hrDataSource.resumeReconnection()
        if (isStarted) {
            when (_sessionState.value.acquisition) {
                is EcgAcquisitionState.Streaming,
                is EcgAcquisitionState.Starting -> return
                else -> {
                    startConnectionObserver()
                    startAllStreams()
                    _sessionState.value = _sessionState.value.copy(
                        acquisition = EcgAcquisitionState.Starting,
                        plot = EcgPlotState.LIVE,
                        streamWarning = null
                    )
                }
            }
            return
        }
        isStarted = true

        startConnectionObserver()
        startAllStreams()
        _sessionState.value = _sessionState.value.copy(
            acquisition = EcgAcquisitionState.Starting,
            plot = EcgPlotState.LIVE,
            streamWarning = null
        )
    }

    fun stop() {
        stopRecording()
        hrDataSource.stopReconnection()
        isStarted = false
        ecgJob?.cancel()
        hrJob?.cancel()
        connectionJob?.cancel()
        hrRestartJob?.cancel()
        ecgRestartJob?.cancel()
        ecgJob = null
        hrJob = null
        connectionJob = null
        hrRestartJob = null
        ecgRestartJob = null
        hrRestartAttempt = 0
        ecgRestartAttempt = 0
        streamRestartNeededAfterReconnect = false
        publishSnapshot()
        _sessionState.value = _sessionState.value.copy(
            acquisition = EcgAcquisitionState.Stopped,
            plot = EcgPlotState.STOPPED,
            streamWarning = null
        )
    }

    fun pausePlot() {
        _sessionState.value = _sessionState.value.copy(plot = EcgPlotState.PAUSED)
    }

    fun resumePlot() {
        if (_sessionState.value.acquisition is EcgAcquisitionState.Stopped) return
        _sessionState.value = _sessionState.value.copy(plot = EcgPlotState.LIVE)
        publishSnapshot()
    }

    fun pausePlotFromGesture() {
        if (_sessionState.value.acquisition is EcgAcquisitionState.Stopped) return
        _sessionState.value = _sessionState.value.copy(plot = EcgPlotState.PAUSED)
    }

    fun clearBuffer() {
        buffer.clear()
        publishSnapshot()
    }

    fun startRecording(recordStartMillis: Long = System.currentTimeMillis()) {
        val writer = recordingWriter
            ?: throw IllegalStateException("ECG recording directory is not configured")
        try {
            val result = writer.start(snapshot.value, recordStartMillis)
            _sessionState.value = _sessionState.value.copy(
                recording = EcgRecordingState.Recording(
                    fileName = result.fileName,
                    firstSampleTimestampNanos = result.firstSampleTimestampNanos,
                    startedAtEpochMillis = recordStartMillis
                )
            )
        } catch (t: Throwable) {
            _sessionState.value = _sessionState.value.copy(
                recording = EcgRecordingState.Error(
                    t.message ?: "Unable to start ECG recording"
                )
            )
        }
    }

    fun stopRecording() {
        val writer = recordingWriter ?: return
        if (!writer.isRecording) return
        try {
            writer.stop()
            _sessionState.value = _sessionState.value.copy(
                recording = EcgRecordingState.Idle
            )
        } catch (t: Throwable) {
            _sessionState.value = _sessionState.value.copy(
                recording = EcgRecordingState.Error(
                    t.message ?: "Unable to finalize ECG recording"
                )
            )
        }
    }

    fun toggleRecording(recordStartMillis: Long = System.currentTimeMillis()) {
        if (recordingWriter?.isRecording == true) {
            stopRecording()
        } else {
            startRecording(recordStartMillis)
        }
    }

    fun close() {
        stop()
        if (ownsScope) ownerScope.cancel()
    }

    private fun startConnectionObserver() {
        connectionJob?.cancel()
        connectionJob = ownerScope.launch {
            hrDataSource.connectionState.collect { connection ->
                when (connection) {
                    is ConnectionState.Error -> {
                        if (isStarted) {
                            ecgJob?.cancel()
                            hrJob?.cancel()
                            streamRestartNeededAfterReconnect = true
                            _sessionState.value = _sessionState.value.copy(
                                acquisition = EcgAcquisitionState.Starting,
                                streamWarning = connection.message
                            )
                        }
                    }
                    is ConnectionState.Connected -> {
                        if (isStarted && streamRestartNeededAfterReconnect) {
                            streamRestartNeededAfterReconnect = false
                            ecgJob?.cancel()
                            hrJob?.cancel()
                            firstEcgSampleInSubscription = true
                            startAllStreams()
                        }
                    }
                    ConnectionState.Disconnected -> {
                        if (isStarted) {
                            ecgJob?.cancel()
                            hrJob?.cancel()
                            ecgJob = null
                            hrJob = null
                            streamRestartNeededAfterReconnect = true
                            _sessionState.value = _sessionState.value.copy(
                                acquisition = EcgAcquisitionState.Starting,
                                streamWarning = "Polar H10 disconnected — reconnecting"
                            )
                        }
                    }
                    else -> Unit
                }
            }
        }
    }

    private fun startAllStreams() {
        firstEcgSampleInSubscription = true
        hrRestartAttempt = 0
        ecgRestartAttempt = 0
        startStream(StreamChannel.HR)
        startStream(StreamChannel.ECG)
    }

    private fun startStream(channel: StreamChannel) {
        when (channel) {
            StreamChannel.HR -> startHrCollection()
            StreamChannel.ECG -> startEcgCollection()
        }
    }

    @OptIn(FlowPreview::class)
    private fun startHrCollection() {
        hrJob?.cancel()
        hrJob = ownerScope.launch {
            var receivedAnyHrSample = false
            hrDataSource.streamHr()
                .timeout(HR_STALL_TIMEOUT_SECONDS.seconds)
                .catch { throwable ->
                    if (throwable is CancellationException &&
                        throwable !is TimeoutCancellationException
                    ) {
                        throw throwable
                    }
                    val message = when (throwable) {
                        is TimeoutCancellationException -> {
                            if (receivedAnyHrSample) {
                                "HR stream stalled for more than 5 seconds"
                            } else {
                                "HR stream unavailable (no HR packets received within 5 seconds)"
                            }
                        }
                        else -> throwable.message
                            ?: "HR stream unavailable"
                    }
                    scheduleStreamRestart(StreamChannel.HR, message)
                }
                .collect { sample ->
                    receivedAnyHrSample = true
                    hrRestartAttempt = 0
                    _sessionState.value = _sessionState.value.copy(
                        heartRateBpm = sample.hr,
                        latestRrIntervalMs = sample.rrsMs.lastOrNull(),
                        lastHrPacketEpochMillis = System.currentTimeMillis(),
                        streamWarning = clearWarningPrefix(
                            _sessionState.value.streamWarning,
                            "HR stream"
                        )
                    )
                }
        }
    }

    @OptIn(FlowPreview::class)
    private fun startEcgCollection() {
        ecgJob?.cancel()
        ecgJob = ownerScope.launch {
            try {
                var receivedAnyEcgSample = false
                hrDataSource.streamEcg()
                    .timeout(ECG_STALL_TIMEOUT_SECONDS.seconds)
                    .catch { throwable ->
                        if (throwable is CancellationException &&
                            throwable !is TimeoutCancellationException
                        ) {
                            throw throwable
                        }
                        val message = when (throwable) {
                            is TimeoutCancellationException -> {
                                if (receivedAnyEcgSample) {
                                    "ECG stream stalled for more than 5 seconds"
                                } else {
                                    "ECG stream unavailable (no ECG packets received within 5 seconds)"
                                }
                            }
                            else -> throwable.message ?: "ECG stream stopped unexpectedly"
                        }
                        scheduleStreamRestart(StreamChannel.ECG, message)
                    }
                    .collect { sample ->
                        receivedAnyEcgSample = true
                        ecgRestartAttempt = 0
                        if (firstEcgSampleInSubscription) {
                            buffer.startNewSegment(sample.timestamp)
                            firstEcgSampleInSubscription = false
                        }
                        buffer.append(sample.voltage, sample.timestamp)
                        if (_sessionState.value.acquisition !is EcgAcquisitionState.Streaming) {
                            _sessionState.value = _sessionState.value.copy(
                                acquisition = EcgAcquisitionState.Streaming
                            )
                        }
                        _sessionState.value = _sessionState.value.copy(
                            lastEcgPacketEpochMillis = System.currentTimeMillis(),
                            streamWarning = clearWarningPrefix(
                                _sessionState.value.streamWarning,
                                "ECG stream"
                            )
                        )
                        recordingWriter?.takeIf { it.isRecording }?.let { writer ->
                            try {
                                writer.appendLive(
                                    EcgBufferSample(
                                        sampleIndex = buffer.newestSampleIndex,
                                        timestampNanos = sample.timestamp,
                                        voltage = sample.voltage
                                    )
                                )
                            } catch (t: Throwable) {
                                _sessionState.value = _sessionState.value.copy(
                                    recording = EcgRecordingState.Error(
                                        t.message ?: "Unable to append ECG recording"
                                    )
                                )
                            }
                        }
                        publishSnapshotIfNeeded()
                    }
            } catch (throwable: Throwable) {
                if (throwable is CancellationException) return@launch
                val message = throwable.message ?: "Unable to start ECG stream"
                scheduleStreamRestart(StreamChannel.ECG, message)
            }
        }
    }

    private fun scheduleStreamRestart(channel: StreamChannel, message: String) {
        if (!isStarted) return
        _sessionState.value = when (channel) {
            StreamChannel.ECG -> _sessionState.value.copy(
                acquisition = EcgAcquisitionState.Starting,
                streamWarning = message
            )
            StreamChannel.HR -> _sessionState.value.copy(
                streamWarning = message
            )
        }
        val existingJob = when (channel) {
            StreamChannel.HR -> hrRestartJob
            StreamChannel.ECG -> ecgRestartJob
        }
        if (existingJob?.isActive == true) return
        val restartJob = ownerScope.launch {
            if (!isActive) return@launch
            delay(restartDelayMs(channel, message))
            if (!isStarted) return@launch
            if (channel == StreamChannel.ECG) {
                firstEcgSampleInSubscription = true
            }
            startStream(channel)
        }
        when (channel) {
            StreamChannel.HR -> {
                hrRestartAttempt += 1
                hrRestartJob = restartJob
            }
            StreamChannel.ECG -> {
                ecgRestartAttempt += 1
                ecgRestartJob = restartJob
            }
        }
    }

    private fun restartDelayMs(channel: StreamChannel, message: String): Long {
        val readinessWarning = isFeatureReadinessWarning(message)
        if (!readinessWarning) return STREAM_RESTART_DELAY_MS

        val attempt = when (channel) {
            StreamChannel.HR -> hrRestartAttempt + 1
            StreamChannel.ECG -> ecgRestartAttempt + 1
        }
        val steppedDelay = STREAM_RESTART_DELAY_MS * attempt
        return min(steppedDelay, STREAM_RESTART_MAX_DELAY_MS)
    }

    private fun isFeatureReadinessWarning(message: String): Boolean {
        val normalized = message.lowercase()
        return normalized.contains("feature not ready") ||
            normalized.contains("online streaming feature not ready") ||
            normalized.contains("streaming feature not ready")
    }

    private fun clearWarningPrefix(current: String?, prefix: String): String? {
        if (current == null) return null
        return if (current.startsWith(prefix)) null else current
    }

    private fun setAcquisitionError(message: String) {
        isStarted = false
        stopRecording()
        publishSnapshot()
        _sessionState.value = _sessionState.value.copy(
            acquisition = EcgAcquisitionState.Error(message),
            plot = EcgPlotState.STOPPED,
            streamWarning = message
        )
    }

    private fun publishSnapshotIfNeeded() {
        publishSnapshot()
    }

    private fun publishSnapshot() {
        _snapshot.value = buffer.snapshot()
    }

    companion object {
        private const val HR_STALL_TIMEOUT_SECONDS = 5L
        private const val ECG_STALL_TIMEOUT_SECONDS = 5L
        private const val STREAM_RESTART_DELAY_MS = 3_000L
        private const val STREAM_RESTART_MAX_DELAY_MS = 30_000L
    }

    private enum class StreamChannel {
        HR,
        ECG
    }
}
