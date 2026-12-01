package com.hrv.biofeedback.data.ble.polar

import android.content.Context
import android.util.Log
import com.hrv.biofeedback.domain.model.AccSample
import com.hrv.biofeedback.domain.model.BleDevice
import com.hrv.biofeedback.domain.model.ConnectionState
import com.hrv.biofeedback.domain.model.EcgSample as DomainEcgSample
import com.hrv.biofeedback.domain.model.HrSample
import com.hrv.biofeedback.domain.repository.HrDataSource
import com.polar.sdk.api.PolarBleApi
import com.polar.sdk.api.PolarBleApiCallbackProvider
import com.polar.sdk.api.PolarBleApiDefaultImpl
import com.polar.sdk.api.model.EcgSample as PolarEcgSample
import com.polar.sdk.api.model.PolarDeviceInfo
import com.polar.sdk.api.model.PolarHrData
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.delay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class PolarHrSource @Inject constructor(
    @ApplicationContext private val context: Context
) : HrDataSource {

    companion object {
        private const val TAG = "PolarHrSource"
        private const val ONLINE_STREAMING_READY_TIMEOUT_MS = 15_000L
        private const val ONLINE_STREAMING_READY_POLL_INTERVAL_MS = 200L
        private const val RECONNECT_MAX_DELAY_MS = 30_000L
    }

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    override val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _batteryLevel = MutableStateFlow(-1)
    override val batteryLevel: StateFlow<Int> = _batteryLevel.asStateFlow()

    // Passive HR from callback (always active when connected, doesn't conflict with streaming)
    private val _lastHr = MutableStateFlow(0)
    val lastHr: StateFlow<Int> = _lastHr.asStateFlow()
    private val hrNotifications = MutableSharedFlow<PolarHrData.PolarHrSample>(
        replay = 0,
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    private var connectedDeviceId: String? = null
    private var desiredDeviceId: String? = null
    private var reconnectJob: Job? = null
    private var reconnectAttempt = 0
    private var reconnectionEnabled = true
    private val reconnectScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val onlineStreamingReadyDeviceIds = mutableSetOf<String>()

    @Suppress("OVERRIDE_DEPRECATION")
    private val api: PolarBleApi by lazy {
        PolarBleApiDefaultImpl.defaultImplementation(
            context,
            setOf(
                PolarBleApi.PolarBleSdkFeature.FEATURE_HR,
                PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_ONLINE_STREAMING
            )
        ).also { polarApi ->
            polarApi.setAutomaticReconnection(true)
            polarApi.setApiCallback(object : PolarBleApiCallbackProvider {
                override fun blePowerStateChanged(powered: Boolean) {
                    Log.d(TAG, "BLE power: $powered")
                    if (!powered) {
                        _connectionState.value = ConnectionState.Error("Bluetooth is turned off")
                        reconnectionEnabled = false
                        cancelReconnect()
                    } else {
                        reconnectionEnabled = true
                        desiredDeviceId?.let { scheduleReconnect(it) }
                    }
                }

                override fun deviceConnected(polarDeviceInfo: PolarDeviceInfo) {
                    Log.d(TAG, "Device connected: ${polarDeviceInfo.deviceId}")
                    connectedDeviceId = polarDeviceInfo.deviceId
                    desiredDeviceId = polarDeviceInfo.deviceId
                    reconnectAttempt = 0
                    reconnectJob?.cancel()
                    reconnectJob = null
                    synchronized(onlineStreamingReadyDeviceIds) {
                        onlineStreamingReadyDeviceIds.remove(polarDeviceInfo.deviceId)
                    }
                    _connectionState.value = ConnectionState.Connected(
                        deviceId = polarDeviceInfo.deviceId,
                        deviceName = polarDeviceInfo.name
                    )
                }

                override fun deviceConnecting(polarDeviceInfo: PolarDeviceInfo) {
                    _connectionState.value = ConnectionState.Connecting
                }

                override fun deviceDisconnected(polarDeviceInfo: PolarDeviceInfo) {
                    connectedDeviceId = null
                    synchronized(onlineStreamingReadyDeviceIds) {
                        onlineStreamingReadyDeviceIds.remove(polarDeviceInfo.deviceId)
                    }
                    _connectionState.value = ConnectionState.Disconnected
                    if (reconnectionEnabled) {
                        desiredDeviceId?.let { scheduleReconnect(it) }
                    }
                }

                override fun bleSdkFeatureReady(
                    identifier: String,
                    feature: PolarBleApi.PolarBleSdkFeature
                ) {
                    Log.d(TAG, "Feature ready: $feature for $identifier")
                    if (feature == PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_ONLINE_STREAMING) {
                        synchronized(onlineStreamingReadyDeviceIds) {
                            onlineStreamingReadyDeviceIds.add(identifier)
                        }
                    }
                }

                override fun disInformationReceived(identifier: String, uuid: UUID, value: String) {
                    Log.d(TAG, "Device info: $uuid = $value")
                }

                override fun disInformationReceived(
                    identifier: String,
                    disInfo: com.polar.androidcommunications.api.ble.model.DisInfo
                ) {
                    Log.d(TAG, "Device info: $disInfo")
                }

                override fun batteryLevelReceived(identifier: String, level: Int) {
                    Log.d(TAG, "Battery level: $level%")
                    _batteryLevel.value = level
                }

                override fun hrNotificationReceived(identifier: String, data: PolarHrData.PolarHrSample) {
                    // Passive HR updates (always active when connected, no streaming needed)
                    _lastHr.value = data.hr
                    hrNotifications.tryEmit(data)
                }

                override fun bleSdkFeaturesReadiness(
                    identifier: String,
                    ready: List<PolarBleApi.PolarBleSdkFeature>,
                    unavailable: List<PolarBleApi.PolarBleSdkFeature>
                ) {
                    Log.d(TAG, "Features readiness - ready: $ready, unavailable: $unavailable")
                }

                override fun batteryChargingStatusReceived(
                    identifier: String,
                    chargingStatus: com.polar.androidcommunications.api.ble.model.gatt.client.ChargeState
                ) {
                    Log.d(TAG, "Charging: $chargingStatus")
                }

                override fun powerSourcesStateReceived(
                    identifier: String,
                    powerSourcesState: com.polar.androidcommunications.api.ble.model.gatt.client.PowerSourcesState
                ) {
                    Log.d(TAG, "Power sources: $powerSourcesState")
                }

                override fun htsNotificationReceived(
                    identifier: String,
                    data: com.polar.sdk.api.model.PolarHealthThermometerData
                ) {
                    // Not used for HRV biofeedback
                }
            })
        }
    }

    override fun scanForDevices(): Flow<BleDevice> = callbackFlow {
        _connectionState.value = ConnectionState.Scanning

        api.searchForDevice().collect { deviceInfo ->
            trySend(
                BleDevice(
                    deviceId = deviceInfo.deviceId,
                    name = deviceInfo.name.ifEmpty { "Unknown (${deviceInfo.deviceId})" },
                    rssi = deviceInfo.rssi,
                    isPolar = true
                )
            )
        }

        awaitClose {
            if (_connectionState.value is ConnectionState.Scanning) {
                _connectionState.value = ConnectionState.Disconnected
            }
        }
    }

    override suspend fun stopScan() {
        if (_connectionState.value is ConnectionState.Scanning) {
            _connectionState.value = ConnectionState.Disconnected
        }
    }

    override suspend fun connect(deviceId: String) {
        try {
            _connectionState.value = ConnectionState.Connecting
            connectedDeviceId = deviceId
            desiredDeviceId = deviceId
            reconnectionEnabled = true
            reconnectAttempt = 0
            reconnectJob?.cancel()
            reconnectJob = null
            synchronized(onlineStreamingReadyDeviceIds) {
                onlineStreamingReadyDeviceIds.remove(deviceId)
            }
            api.connectToDevice(deviceId)
        } catch (e: Exception) {
            Log.e(TAG, "Connect error", e)
            _connectionState.value = ConnectionState.Error("Connection failed: ${e.message}")
        }
    }

    override suspend fun disconnect() {
        desiredDeviceId = null
        reconnectionEnabled = false
        cancelReconnect()
        connectedDeviceId?.let { deviceId ->
            try {
                api.disconnectFromDevice(deviceId)
            } catch (e: Exception) {
                Log.e(TAG, "Disconnect error", e)
            }
        }
        connectedDeviceId = null
        _connectionState.value = ConnectionState.Disconnected
    }

    override fun stopReconnection() {
        reconnectionEnabled = false
        cancelReconnect()
    }

    override fun resumeReconnection() {
        reconnectionEnabled = true
        desiredDeviceId?.let { deviceId ->
            if (connectedDeviceId != deviceId) {
                scheduleReconnect(deviceId)
            }
        }
    }

    private fun scheduleReconnect(deviceId: String) {
        if (!reconnectionEnabled) return
        if (reconnectJob?.isActive == true) return
        reconnectJob = reconnectScope.launch {
            reconnectAttempt += 1
            val delayMs = minOf(
                3_000L * reconnectAttempt,
                RECONNECT_MAX_DELAY_MS
            )
            delay(delayMs)
            if (desiredDeviceId != deviceId) return@launch
            if (connectedDeviceId == deviceId) return@launch
            try {
                _connectionState.value = ConnectionState.Connecting
                api.connectToDevice(deviceId)
            } catch (t: Throwable) {
                Log.w(TAG, "Reconnect failed for $deviceId", t)
                reconnectJob = null
                scheduleReconnect(deviceId)
            }
        }
    }

    private fun cancelReconnect() {
        reconnectJob?.cancel()
        reconnectJob = null
        reconnectAttempt = 0
    }

    override fun streamHr(): Flow<HrSample> {
        return flow {
            hrNotifications.collect { sample ->
                if (sample.hr > 0) {
                    emit(
                        HrSample(
                            hr = sample.hr,
                            rrsMs = sample.rrsMs,
                            timestamp = System.currentTimeMillis(),
                            contactDetected = sample.contactStatus
                        )
                    )
                }
            }
        }
    }

    override fun streamEcg(): Flow<DomainEcgSample> {
        val deviceId = connectedDeviceId
            ?: throw IllegalStateException("No device connected")

        return flow {
            try {
                waitForOnlineStreamingReady(deviceId)
                val settings = api.requestStreamSettings(deviceId, PolarBleApi.PolarDeviceDataType.ECG)
                api.startEcgStreaming(deviceId, settings.maxSettings()).collect { ecgData ->
                    ecgData.samples.forEach { sample ->
                        // PolarEcgDataSample is sealed; PolarEcgSample subclass has .voltage
                        if (sample is PolarEcgSample) {
                            emit(
                                DomainEcgSample(
                                    timestamp = sample.timeStamp,
                                    voltage = sample.voltage
                                )
                            )
                        }
                    }
                }
            } catch (t: Throwable) {
                throw IllegalStateException(classifyEcgStreamFailure(t), t)
            }
        }
    }

    override fun streamAcc(): Flow<AccSample> {
        val deviceId = connectedDeviceId
            ?: throw IllegalStateException("No device connected")

        return flow {
            val settings = api.requestStreamSettings(deviceId, PolarBleApi.PolarDeviceDataType.ACC)
            api.startAccStreaming(deviceId, settings.maxSettings()).collect { accData ->
                accData.samples.forEach { sample ->
                    emit(
                        AccSample(
                            timestamp = sample.timeStamp,
                            x = sample.x,
                            y = sample.y,
                            z = sample.z
                        )
                    )
                }
            }
        }
    }

    private fun classifyEcgStreamFailure(throwable: Throwable): String {
        val message = throwable.message.orEmpty()
        val normalized = message.lowercase(Locale.US)
        if (
            normalized.contains("feature not ready") ||
            normalized.contains("online streaming not ready") ||
            normalized.contains("not ready yet")
        ) {
            return "ECG streaming feature not ready yet"
        }
        if (
            normalized.contains("busy") ||
            normalized.contains("in use") ||
            normalized.contains("already") ||
            normalized.contains("not available")
        ) {
            return "ECG stream unavailable (possibly in use by another device/app)"
        }
        return if (message.isNotBlank()) {
            "Unable to start ECG stream: $message"
        } else {
            "Unable to start ECG stream"
        }
    }

    private suspend fun waitForOnlineStreamingReady(deviceId: String) {
        if (isOnlineStreamingReady(deviceId)) return

        val deadline = System.currentTimeMillis() + ONLINE_STREAMING_READY_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            if (connectedDeviceId != deviceId) {
                throw IllegalStateException("Device disconnected while preparing ECG streaming")
            }
            if (isOnlineStreamingReady(deviceId)) return
            delay(ONLINE_STREAMING_READY_POLL_INTERVAL_MS)
        }

        throw IllegalStateException("ECG online streaming feature not ready")
    }

    private fun isOnlineStreamingReady(deviceId: String): Boolean {
        if (api.isFeatureReady(deviceId, PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_ONLINE_STREAMING)) {
            synchronized(onlineStreamingReadyDeviceIds) {
                onlineStreamingReadyDeviceIds.add(deviceId)
            }
            return true
        }
        synchronized(onlineStreamingReadyDeviceIds) {
            return onlineStreamingReadyDeviceIds.contains(deviceId)
        }
    }

    private fun classifyHrStreamFailure(throwable: Throwable): String {
        val message = throwable.message.orEmpty()
        val normalized = message.lowercase(Locale.US)
        if (
            normalized.contains("busy") ||
            normalized.contains("in use") ||
            normalized.contains("already") ||
            normalized.contains("not available")
        ) {
            return "HR stream unavailable (possibly in use by another device/app)"
        }
        return if (message.isNotBlank()) {
            "Unable to start HR stream: $message"
        } else {
            "Unable to start HR stream"
        }

    }
}
