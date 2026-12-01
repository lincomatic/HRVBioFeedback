package com.hrv.biofeedback.presentation.device

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hrv.biofeedback.data.ble.polar.PolarHrSource
import com.hrv.biofeedback.data.local.preferences.UserPreferences
import com.hrv.biofeedback.domain.model.BleDevice
import com.hrv.biofeedback.domain.model.ConnectionState
import com.hrv.biofeedback.domain.repository.HrDataSource
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class DeviceConnectionViewModel @Inject constructor(
    private val hrDataSource: HrDataSource,
    private val userPreferences: UserPreferences
) : ViewModel() {

    val connectionState: StateFlow<ConnectionState> = hrDataSource.connectionState
    val batteryLevel: StateFlow<Int> = hrDataSource.batteryLevel

    // Use passive HR from callback — does NOT start a streaming session,
    // so it won't conflict with Training/Assessment/MorningCheck streams.
    val currentHr: StateFlow<Int> = (hrDataSource as PolarHrSource).lastHr

    private val _discoveredDevices = MutableStateFlow<List<BleDevice>>(emptyList())
    val discoveredDevices: StateFlow<List<BleDevice>> = _discoveredDevices.asStateFlow()

    private var scanJob: Job? = null
    private var autoReconnectAttempted = false
    private var permissionsGranted = false

    init {
        viewModelScope.launch {
            connectionState.collect { state ->
                when (state) {
                    is ConnectionState.Connected -> {
                        userPreferences.setLastConnectedDeviceId(state.deviceId)
                        stopScan()
                    }

                    is ConnectionState.Disconnected,
                    is ConnectionState.Error,
                    is ConnectionState.Scanning,
                    is ConnectionState.Connecting -> {
                        if (permissionsGranted) {
                            startContinuousScan()
                        }
                    }
                }
            }
        }
    }

    fun onBluetoothPermissionsGranted() {
        permissionsGranted = true
        if (connectionState.value !is ConnectionState.Connected) {
            startContinuousScan()
        }
        tryAutoReconnect()
    }

    private fun startContinuousScan() {
        if (scanJob?.isActive == true) return

        scanJob = viewModelScope.launch {
            while (true) {
                hrDataSource.scanForDevices()
                    .catch { /* scan ended or error; restart shortly */ }
                    .collect { device ->
                        val current = _discoveredDevices.value.toMutableList()
                        if (current.none { it.deviceId == device.deviceId }) {
                            current.add(device)
                            _discoveredDevices.value = current
                        }
                    }
                delay(1_000)
            }
        }
    }

    private fun tryAutoReconnect() {
        if (autoReconnectAttempted) return
        autoReconnectAttempted = true

        viewModelScope.launch {
            if (connectionState.value is ConnectionState.Connected ||
                connectionState.value is ConnectionState.Connecting
            ) {
                return@launch
            }

            val lastDeviceId = userPreferences.lastConnectedDeviceId.first()
            if (!lastDeviceId.isNullOrBlank()) {
                hrDataSource.connect(lastDeviceId)
            }
        }
    }

    private fun stopScan() {
        scanJob?.cancel()
        scanJob = null
        viewModelScope.launch { hrDataSource.stopScan() }
    }

    fun connect(deviceId: String) {
        val state = connectionState.value
        if (state is ConnectionState.Connected && state.deviceId == deviceId) return
        if (state is ConnectionState.Connecting) return

        viewModelScope.launch {
            hrDataSource.connect(deviceId)
        }
    }

    fun disconnect() {
        viewModelScope.launch { hrDataSource.disconnect() }
    }

    override fun onCleared() {
        super.onCleared()
        stopScan()
    }
}
