package com.example.ui.host

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.SmsBridgeApp
import com.example.data.repository.AuthRepository
import com.example.data.repository.CallRepository
import com.example.data.repository.SmsRepository
import com.example.domain.model.CallRecord
import com.example.domain.model.ConnectedDevice
import com.example.domain.model.SmsMessage
import com.example.recording.HostRecordingStreamPlayer
import com.example.recording.RecordingStreamUiState
import com.example.analytics.AnalyticsTimeRange
import com.example.analytics.SmsAnalyticsEngine
import com.example.analytics.SmsAnalyticsSnapshot
import com.example.util.HostNotificationManager
import com.example.util.OtpExtractor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class HostTab {
    MESSAGES,
    CALLS
}

@OptIn(ExperimentalCoroutinesApi::class)
class HostViewModel(
    private val authRepository: AuthRepository,
    private val smsRepository: SmsRepository,
    private val callRepository: CallRepository = SmsBridgeApp.instance.callRepository
) : ViewModel() {

    private val _selectedTab = MutableStateFlow(HostTab.MESSAGES)
    val selectedTab: StateFlow<HostTab> = _selectedTab.asStateFlow()

    fun selectTab(tab: HostTab) {
        _selectedTab.value = tab
        exitSelectionMode()
        exitCallSelectionMode()
    }

    private val _hostCode = MutableStateFlow("")
    val hostCode: StateFlow<String> = _hostCode.asStateFlow()

    // ── P2P Adaptive Call Recording Player (Zero DB Audio Storage) ──
    private val recordingStreamPlayer = HostRecordingStreamPlayer(
        context = SmsBridgeApp.instance,
        signalingSource = SmsBridgeApp.instance.recordingSignalingSource,
        scope = viewModelScope
    )
    val recordingStreamState: StateFlow<RecordingStreamUiState> = recordingStreamPlayer.state

    fun togglePlayCallRecording(call: CallRecord) {
        viewModelScope.launch {
            val code = _hostCode.value.ifBlank { authRepository.getHostCode() }
            val myUid = SmsBridgeApp.instance.preferencesRepository.getOrCreateDeviceUid()
            recordingStreamPlayer.togglePlayCall(code, myUid, call)
        }
    }

    fun seekCallRecording(positionMs: Long) {
        recordingStreamPlayer.seekTo(positionMs)
    }

    fun stopCallRecording() {
        recordingStreamPlayer.stop()
    }

    init {
        viewModelScope.launch {
            val code = authRepository.getHostCode()
            _hostCode.value = code
            if (code.isNotEmpty()) {
                callRepository.syncLatestCallsFromCloud(code, limit = 25)
                smsRepository.syncLatestMessagesFromCloud(code, limit = 25)
            }
        }
    }

    val hostPhoneNumber: StateFlow<String> = SmsBridgeApp.instance.preferencesRepository
        .hostPhoneNumberFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "")

    fun updateHostPhoneNumber(phone: String) {
        viewModelScope.launch {
            SmsBridgeApp.instance.preferencesRepository.setHostPhoneNumber(phone)
            val code = _hostCode.value
            if (code.isNotBlank()) {
                SmsBridgeApp.instance.firestoreSource.saveHostPhoneNumber(code, phone)
            }
        }
    }

    val connectedClients: StateFlow<List<Map<String, Any>>> = _hostCode
        .flatMapLatest { code ->
            if (code.isNotEmpty()) {
                smsRepository.observeConnectedClients(code)
            } else {
                flowOf(emptyList())
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _removedClientTimestamps = MutableStateFlow<Map<String, Long>>(emptyMap())

    /** Typed connected devices — used for the management panel */
    val connectedDevices: StateFlow<List<ConnectedDevice>> = combine(
        _hostCode.flatMapLatest { code ->
            if (code.isNotEmpty()) {
                smsRepository.observeConnectedDevices(code)
            } else {
                flowOf(emptyList())
            }
        },
        _removedClientTimestamps
    ) { devices, removedMap ->
        if (removedMap.isEmpty()) {
            devices
        } else {
            devices.filterNot { dev ->
                val uidRemovedAt = if (dev.clientUid.isNotBlank()) removedMap[dev.clientUid] else null
                val nameRemovedAt = if (dev.clientDeviceName.isNotBlank()) {
                    removedMap[dev.clientDeviceName.trim().lowercase()]
                } else null
                val removedAt = maxOf(uidRemovedAt ?: 0L, nameRemovedAt ?: 0L)
                removedAt > 0L && dev.lastSeenAt <= removedAt + 2_000L
            }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val clientDeviceName: StateFlow<String> = connectedDevices
        .map { devices ->
            val active = devices.filter { it.active }
            when {
                active.isEmpty() -> "Waiting for Client..."
                active.size == 1 -> active.first().clientDeviceName
                else -> "${active.size} Clients Connected"
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "Waiting for Client...")

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    private val rawMessages: StateFlow<List<SmsMessage>> = _hostCode
        .flatMapLatest { code ->
            if (code.isNotEmpty()) {
                smsRepository.observeHostSmsList(code)
            } else {
                flowOf(emptyList())
            }
        }
        .map { list ->
            // Sliding-window deduplication (eliminates 5s bucket-boundary duplicates across cloud + cellular fallback)
            val seenIds = mutableSetOf<String>()
            val seenContentTimes = mutableMapOf<String, MutableList<Long>>()
            val deduplicated = mutableListOf<SmsMessage>()
            for (msg in list) {
                if (!seenIds.add(msg.messageId)) continue
                val otp = runCatching {
                    val res = OtpExtractor.extractOtp(msg.body)
                    if (res.isOtp) res.otp else ""
                }.getOrDefault("")
                val contentKey = HostNotificationManager.buildSmsContentKey(msg.sender, msg.body, otp)
                val timestamps = seenContentTimes.getOrPut(contentKey) { mutableListOf() }
                val isDuplicateWindow = timestamps.any { kotlin.math.abs(it - msg.receivedAt) < 120_000L }
                if (!isDuplicateWindow) {
                    timestamps.add(msg.receivedAt)
                    deduplicated.add(msg)
                }
            }
            deduplicated
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val rawCalls: StateFlow<List<CallRecord>> = _hostCode
        .flatMapLatest { code ->
            if (code.isNotEmpty()) {
                callRepository.observeHostCallList(code)
            } else {
                flowOf(emptyList())
            }
        }
        .map { list ->
            // Sliding-window deduplication (eliminates 5s bucket-boundary duplicates across PhoneCallReceiver/CallLog/[CALL ALERT])
            val seenIds = mutableSetOf<String>()
            val seenCallTimes = mutableMapOf<String, MutableList<Long>>()
            val deduplicated = mutableListOf<CallRecord>()
            for (call in list) {
                if (!seenIds.add(call.callId)) continue
                val contentKey = HostNotificationManager.buildCallContentKey(call.phoneNumber, call.callType)
                val timestamps = seenCallTimes.getOrPut(contentKey) { mutableListOf() }
                val isDuplicateWindow = timestamps.any { kotlin.math.abs(it - call.timestamp) < 15_000L }
                if (!isDuplicateWindow) {
                    timestamps.add(call.timestamp)
                    deduplicated.add(call)
                }
            }
            deduplicated
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _analyticsRange = MutableStateFlow(AnalyticsTimeRange.DAYS_7)
    val analyticsRange: StateFlow<AnalyticsTimeRange> = _analyticsRange.asStateFlow()

    fun setAnalyticsRange(range: AnalyticsTimeRange) {
        _analyticsRange.value = range
    }

    val analyticsSnapshot: StateFlow<SmsAnalyticsSnapshot> = combine(
        rawMessages,
        rawCalls,
        _analyticsRange
    ) { messages, calls, range ->
        SmsAnalyticsEngine.computeFromHostMessages(
            messages = messages,
            calls = calls,
            range = range
        )
    }
        .flowOn(Dispatchers.Default)
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5000),
            SmsAnalyticsSnapshot.empty(AnalyticsTimeRange.DAYS_7)
        )

    val isLiveConnected: StateFlow<Boolean> = connectedDevices
        .map { devices -> devices.any { it.active } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    private val _selectedDeviceFilter = MutableStateFlow<String?>(null) // null means All Devices
    val selectedDeviceFilter: StateFlow<String?> = _selectedDeviceFilter.asStateFlow()

    fun setSelectedDeviceFilter(clientUid: String?) {
        _selectedDeviceFilter.value = clientUid
    }

    val filteredMessages: StateFlow<List<SmsMessage>> = combine(rawMessages, _searchQuery, _selectedDeviceFilter) { messages, query, deviceFilter ->
        var list = messages
        if (!deviceFilter.isNullOrEmpty()) {
            list = list.filter {
                it.clientUid == deviceFilter || it.clientDeviceName.equals(deviceFilter, ignoreCase = true)
            }
        }
        if (query.isNotBlank()) {
            list = list.filter {
                it.sender.contains(query, ignoreCase = true) ||
                        it.body.contains(query, ignoreCase = true)
            }
        }
        list
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val filteredCalls: StateFlow<List<CallRecord>> = combine(rawCalls, _searchQuery, _selectedDeviceFilter) { calls, query, deviceFilter ->
        var list = calls
        if (!deviceFilter.isNullOrEmpty()) {
            list = list.filter {
                it.clientUid == deviceFilter || it.clientDeviceName.equals(deviceFilter, ignoreCase = true)
            }
        }
        if (query.isNotBlank()) {
            list = list.filter {
                it.phoneNumber.contains(query, ignoreCase = true) ||
                        it.contactName.contains(query, ignoreCase = true) ||
                        it.callType.name.contains(query, ignoreCase = true)
            }
        }
        list
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val unreadCount: StateFlow<Int> = filteredMessages.map { messages ->
        messages.count { !it.read }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    val unreadCallsCount: StateFlow<Int> = filteredCalls.map { calls ->
        calls.count { !it.read }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    val isAutoStartConfigured: StateFlow<Boolean> = com.example.SmsBridgeApp.instance.preferencesRepository
        .isAutoStartConfiguredFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    fun setAutoStartConfigured(configured: Boolean) {
        viewModelScope.launch {
            com.example.SmsBridgeApp.instance.preferencesRepository.setAutoStartConfigured(configured)
        }
    }

    val isFloatingOtpEnabled: StateFlow<Boolean> = com.example.SmsBridgeApp.instance.preferencesRepository
        .isFloatingOtpEnabledFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    fun setFloatingOtpEnabled(enabled: Boolean) {
        viewModelScope.launch {
            com.example.SmsBridgeApp.instance.preferencesRepository.setFloatingOtpEnabled(enabled)
        }
    }

    val floatingOtpDurationSeconds: StateFlow<Int> = com.example.SmsBridgeApp.instance.preferencesRepository
        .floatingOtpDurationSecondsFlow
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5000),
            com.example.data.datastore.UserPreferencesRepository.DEFAULT_FLOATING_OTP_DURATION_SECONDS
        )

    fun setFloatingOtpDurationSeconds(seconds: Int) {
        viewModelScope.launch {
            com.example.SmsBridgeApp.instance.preferencesRepository.setFloatingOtpDurationSeconds(seconds)
        }
    }

    private data class PaginationState(
        val displayLimit: Int = 25,
        val isLoadingOlder: Boolean = false,
        val hasMoreCloud: Boolean = true
    )

    // Lazy Loading Pagination State - Messages
    private val _messagesPagination = MutableStateFlow(PaginationState())

    val displayLimit: StateFlow<Int> = _messagesPagination
        .map { it.displayLimit }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 25)

    val isLoadingOlderMessages: StateFlow<Boolean> = _messagesPagination
        .map { it.isLoadingOlder }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val hasMoreCloudMessages: StateFlow<Boolean> = _messagesPagination
        .map { it.hasMoreCloud }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)

    val pagedMessages: StateFlow<List<SmsMessage>> = combine(filteredMessages, _messagesPagination) { list, pag ->
        list.take(pag.displayLimit)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val totalMessagesCount: StateFlow<Int> = filteredMessages.map { it.size }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    val hasMoreMessages: StateFlow<Boolean> = combine(filteredMessages, _messagesPagination, _searchQuery) { list, pag, query ->
        if (query.isNotBlank()) list.size > pag.displayLimit else (list.size > pag.displayLimit) || pag.hasMoreCloud
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    fun loadMoreMessages() {
        val current = _messagesPagination.value
        val cachedSize = filteredMessages.value.size
        if (current.displayLimit < cachedSize) {
            _messagesPagination.update { it.copy(displayLimit = it.displayLimit + 25) }
        } else if (current.hasMoreCloud && !current.isLoadingOlder) {
            viewModelScope.launch {
                _messagesPagination.update { it.copy(isLoadingOlder = true) }
                try {
                    val code = _hostCode.value
                    if (code.isNotEmpty()) {
                        val res = smsRepository.loadOlderMessagesFromCloud(code, pageSize = 25)
                        if (res.isSuccess) {
                            val count = res.getOrDefault(0)
                            _messagesPagination.update { state ->
                                state.copy(
                                    hasMoreCloud = if (count < 25) false else state.hasMoreCloud,
                                    displayLimit = state.displayLimit + 25
                                )
                            }
                        }
                    }
                } finally {
                    _messagesPagination.update { it.copy(isLoadingOlder = false) }
                }
            }
        }
    }

    // Lazy Loading Pagination State - Calls
    private val _callsPagination = MutableStateFlow(PaginationState())

    val callsDisplayLimit: StateFlow<Int> = _callsPagination
        .map { it.displayLimit }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 25)

    val isLoadingOlderCalls: StateFlow<Boolean> = _callsPagination
        .map { it.isLoadingOlder }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val hasMoreCloudCalls: StateFlow<Boolean> = _callsPagination
        .map { it.hasMoreCloud }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)

    val pagedCalls: StateFlow<List<CallRecord>> = combine(filteredCalls, _callsPagination) { list, pag ->
        list.take(pag.displayLimit)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val totalCallsCount: StateFlow<Int> = filteredCalls.map { it.size }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    val hasMoreCalls: StateFlow<Boolean> = combine(filteredCalls, _callsPagination, _searchQuery) { list, pag, query ->
        if (query.isNotBlank()) list.size > pag.displayLimit else (list.size > pag.displayLimit) || pag.hasMoreCloud
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    fun loadMoreCalls() {
        val current = _callsPagination.value
        val cachedSize = filteredCalls.value.size
        if (current.displayLimit < cachedSize) {
            _callsPagination.update { it.copy(displayLimit = it.displayLimit + 25) }
        } else if (current.hasMoreCloud && !current.isLoadingOlder) {
            viewModelScope.launch {
                _callsPagination.update { it.copy(isLoadingOlder = true) }
                try {
                    val code = _hostCode.value
                    if (code.isNotEmpty()) {
                        val res = callRepository.loadOlderCallsFromCloud(code, pageSize = 25)
                        if (res.isSuccess) {
                            val count = res.getOrDefault(0)
                            _callsPagination.update { state ->
                                state.copy(
                                    hasMoreCloud = if (count < 25) false else state.hasMoreCloud,
                                    displayLimit = state.displayLimit + 25
                                )
                            }
                        }
                    }
                } finally {
                    _callsPagination.update { it.copy(isLoadingOlder = false) }
                }
            }
        }
    }

    private data class SelectionState(
        val isActive: Boolean = false,
        val selectedIds: Set<String> = emptySet()
    )

    // Multi-Select and Deletion State - Messages
    private val _messageSelection = MutableStateFlow(SelectionState())
    val selectedMessageIds: StateFlow<Set<String>> = _messageSelection
        .map { it.selectedIds }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())

    val isSelectionMode: StateFlow<Boolean> = _messageSelection
        .map { it.isActive }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    fun enterSelectionMode(initialMessageId: String? = null) {
        _messageSelection.value = SelectionState(
            isActive = true,
            selectedIds = initialMessageId?.let(::setOf) ?: emptySet()
        )
    }

    fun exitSelectionMode() {
        _messageSelection.value = SelectionState()
    }

    fun toggleSelection(messageId: String) {
        _messageSelection.update { current ->
            val nextIds = current.selectedIds.toMutableSet().apply {
                if (!add(messageId)) remove(messageId)
            }.toSet()
            SelectionState(isActive = nextIds.isNotEmpty(), selectedIds = nextIds)
        }
    }

    fun selectAll(visibleIds: List<String>) {
        val nextIds = visibleIds.toSet()
        _messageSelection.value = SelectionState(isActive = nextIds.isNotEmpty(), selectedIds = nextIds)
    }

    fun deleteSingleMessage(messageId: String, onComplete: () -> Unit = {}) {
        viewModelScope.launch {
            val code = _hostCode.value
            if (code.isNotEmpty()) {
                smsRepository.deleteSms(code, messageId)
            }
            onComplete()
        }
    }

    fun deleteSelectedMessages(onComplete: () -> Unit = {}) {
        viewModelScope.launch {
            val code = _hostCode.value
            val ids = _messageSelection.value.selectedIds.toList()
            if (code.isNotEmpty() && ids.isNotEmpty()) {
                smsRepository.deleteMultipleSms(code, ids)
            }
            exitSelectionMode()
            onComplete()
        }
    }

    // Multi-Select and Deletion State - Calls
    private val _callSelection = MutableStateFlow(SelectionState())
    val selectedCallIds: StateFlow<Set<String>> = _callSelection
        .map { it.selectedIds }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())

    val isCallSelectionMode: StateFlow<Boolean> = _callSelection
        .map { it.isActive }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    fun enterCallSelectionMode(initialCallId: String? = null) {
        _callSelection.value = SelectionState(
            isActive = true,
            selectedIds = initialCallId?.let(::setOf) ?: emptySet()
        )
    }

    fun exitCallSelectionMode() {
        _callSelection.value = SelectionState()
    }

    fun toggleCallSelection(callId: String) {
        _callSelection.update { current ->
            val nextIds = current.selectedIds.toMutableSet().apply {
                if (!add(callId)) remove(callId)
            }.toSet()
            SelectionState(isActive = nextIds.isNotEmpty(), selectedIds = nextIds)
        }
    }

    fun selectAllCalls(visibleIds: List<String>) {
        val nextIds = visibleIds.toSet()
        _callSelection.value = SelectionState(isActive = nextIds.isNotEmpty(), selectedIds = nextIds)
    }

    fun deleteSingleCall(callId: String, onComplete: () -> Unit = {}) {
        viewModelScope.launch {
            val code = _hostCode.value
            if (code.isNotEmpty()) {
                callRepository.deleteCall(code, callId)
            }
            onComplete()
        }
    }

    fun deleteSelectedCalls(onComplete: () -> Unit = {}) {
        viewModelScope.launch {
            val code = _hostCode.value
            val ids = _callSelection.value.selectedIds.toList()
            if (code.isNotEmpty() && ids.isNotEmpty()) {
                callRepository.deleteMultipleCalls(code, ids)
            }
            exitCallSelectionMode()
            onComplete()
        }
    }

    fun deleteMultipleCallIds(callIds: List<String>, onComplete: () -> Unit = {}) {
        viewModelScope.launch {
            val code = _hostCode.value
            if (code.isNotEmpty() && callIds.isNotEmpty()) {
                callRepository.deleteMultipleCalls(code, callIds)
            }
            onComplete()
        }
    }

    fun onSearchQueryChanged(newQuery: String) {
        _searchQuery.value = newQuery
    }

    fun markMessageAsRead(messageId: String) {
        viewModelScope.launch {
            val code = _hostCode.value
            if (code.isNotEmpty()) {
                smsRepository.markAsRead(code, messageId)
            }
        }
    }

    fun markAllAsRead() {
        viewModelScope.launch {
            val code = _hostCode.value
            if (code.isNotEmpty()) {
                smsRepository.markAllAsRead(code)
            }
        }
    }


    fun markCallAsRead(callId: String) {
        viewModelScope.launch {
            val code = _hostCode.value
            if (code.isNotEmpty()) {
                callRepository.markCallAsRead(code, callId)
            }
        }
    }

    fun markAllCallsAsRead() {
        viewModelScope.launch {
            val code = _hostCode.value
            if (code.isNotEmpty()) {
                callRepository.markAllCallsAsRead(code)
            }
        }
    }

    fun refresh() {
        viewModelScope.launch {
            _isRefreshing.value = true
            _messagesPagination.update { it.copy(hasMoreCloud = true) }
            _callsPagination.update { it.copy(hasMoreCloud = true) }
            try {
                val code = _hostCode.value
                if (code.isNotEmpty()) {
                    callRepository.startHostSync(code, force = true)
                    smsRepository.startHostSync(code, force = true)
                    callRepository.syncLatestCallsFromCloud(code, limit = 25)
                    smsRepository.syncLatestMessagesFromCloud(code, limit = 25)
                }
                kotlinx.coroutines.delay(500)
            } finally {
                _isRefreshing.value = false
            }
        }
    }

    fun switchRole(onRoleReset: () -> Unit) {
        recordingStreamPlayer.stop()
        onRoleReset()
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                val app = SmsBridgeApp.instance
                com.example.util.ServiceStarter.stopServiceSafely(app)
                authRepository.resetRole()
            } catch (e: Exception) {
                // Ignore
            }
        }
    }

    fun logout(onLoggedOut: () -> Unit) {
        recordingStreamPlayer.stop()
        onLoggedOut()
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                val app = SmsBridgeApp.instance
                com.example.util.ServiceStarter.stopServiceSafely(app)
                authRepository.logout()
            } catch (e: Exception) {
                // Ignore
            }
        }
    }

    override fun onCleared() {
        recordingStreamPlayer.stop()
        super.onCleared()
    }

    /**
     * Disconnects and removes a specific client device from this Host.
     * Immediately removes the device from the UI and deletes the link document(s) in Firestore.
     */
    fun disconnectClient(clientUid: String, clientDeviceName: String = "") {
        val now = System.currentTimeMillis()
        val updatedRemovals = _removedClientTimestamps.value.toMutableMap()
        if (clientUid.isNotBlank()) updatedRemovals[clientUid] = now
        if (clientDeviceName.isNotBlank()) updatedRemovals[clientDeviceName.trim().lowercase()] = now
        connectedDevices.value.forEach { dev ->
            if ((clientUid.isNotBlank() && dev.clientUid == clientUid) ||
                (clientDeviceName.isNotBlank() && dev.clientDeviceName.equals(clientDeviceName, ignoreCase = true))
            ) {
                val cutoff = maxOf(now, dev.lastSeenAt)
                if (dev.clientUid.isNotBlank()) updatedRemovals[dev.clientUid] = cutoff
                if (dev.clientDeviceName.isNotBlank()) updatedRemovals[dev.clientDeviceName.trim().lowercase()] = cutoff
            }
        }
        _removedClientTimestamps.value = updatedRemovals

        if (clientDeviceName.isNotBlank() && _selectedDeviceFilter.value.equals(clientDeviceName, ignoreCase = true)) {
            _selectedDeviceFilter.value = null
        }
        viewModelScope.launch {
            val code = _hostCode.value
            if (code.isNotEmpty()) {
                smsRepository.disconnectClient(code, clientUid, clientDeviceName)
            }
        }
    }

    /**
     * Sends a real-time command to the client device to query its live GPS location.
     */
    fun requestClientLocation(clientUid: String, onResult: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            val code = _hostCode.value
            if (code.isNotEmpty()) {
                val res = smsRepository.requestClientLocation(code, clientUid)
                onResult(res.isSuccess)
            } else {
                onResult(false)
            }
        }
    }

    /**
     * Sends a target call-recording folder path hint to a Client device so it prompts
     * the user with 1-tap SAF confirmation pre-navigated straight to that folder.
     */
    fun requestClientRecordingFolder(
        clientUid: String,
        folderPath: String,
        onResult: (Boolean) -> Unit = {}
    ) {
        viewModelScope.launch {
            val code = _hostCode.value
            if (code.isNotEmpty() && clientUid.isNotBlank() && folderPath.isNotBlank()) {
                val res = smsRepository.requestClientRecordingFolder(code, clientUid, folderPath)
                onResult(res.isSuccess)
            } else {
                onResult(false)
            }
        }
    }
}
