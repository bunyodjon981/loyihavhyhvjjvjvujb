package com.example.ui

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.os.PowerManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.MonitorApplication
import com.example.data.db.AccountStatus
import com.example.data.db.LogLevel
import com.example.data.db.MonitorLogEntity
import com.example.data.db.SentCodeEntity
import com.example.data.db.TelegramAccountEntity
import com.example.data.preferences.AppSettings
import com.example.service.MonitorForegroundService
import com.example.state.MonitorRuntimeState
import com.example.state.MonitorRuntimeUiState
import com.example.stream.HlsFrameGrabber
import com.example.stream.PromoOcrDetector
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as MonitorApplication
    private val dao = app.database.monitorDao()
    private val settingsRepo = app.settingsRepository
    private val telegramManager = app.telegramSessionManager

    private val frameGrabber = HlsFrameGrabber(app)
    private val ocrDetector = PromoOcrDetector()

    val runtimeState: StateFlow<MonitorRuntimeUiState> = MonitorRuntimeState.state

    val accounts: StateFlow<List<TelegramAccountEntity>> = dao.observeAccounts()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val logs: StateFlow<List<MonitorLogEntity>> = dao.observeLogs()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val sentCodes: StateFlow<List<SentCodeEntity>> = dao.observeSentCodes()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val settings: StateFlow<AppSettings> = settingsRepo.settingsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), AppSettings())

    private val _selectedAccountIdForAuth = MutableStateFlow<Long?>(null)
    val selectedAccountIdForAuth: StateFlow<Long?> = _selectedAccountIdForAuth.asStateFlow()

    private val _authErrorMessage = MutableStateFlow<String?>(null)
    val authErrorMessage: StateFlow<String?> = _authErrorMessage.asStateFlow()

    private val _toastEvents = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val toastEvents = _toastEvents.asSharedFlow()

    private val _isBusy = MutableStateFlow(false)
    val isBusy: StateFlow<Boolean> = _isBusy.asStateFlow()

    fun startMonitorService() {
        viewModelScope.launch {
            val connected = accounts.value.filter { it.status == AccountStatus.CONNECTED }
            if (connected.isNotEmpty() && connected.none { it.isActive }) {
                telegramManager.setAllConnectedAccountsActive(true)
            }
            MonitorForegroundService.start(app)
            _toastEvents.emit("24/7 kuzatuv servisi ishga tushirildi")
        }
    }

    fun stopMonitorService() {
        MonitorForegroundService.stop(app)
        _toastEvents.tryEmit("Kuzatuv servisi to'xtatildi")
    }

    fun sendManualCode(code: String) {
        viewModelScope.launch {
            if (code.isBlank()) {
                _toastEvents.emit("Kodni kiriting")
                return@launch
            }
            _isBusy.value = true
            val currentBmp = runtimeState.value.latestFrameBitmap
            val shotPath = if (currentBmp != null && !currentBmp.isRecycled) {
                frameGrabber.saveScreenshotToHistory(currentBmp)
            } else {
                null
            }
            val result = telegramManager.sendPromoCode(code, isManual = true, screenshotPath = shotPath)
            _isBusy.value = false
            result.onSuccess { count ->
                _toastEvents.emit("Kod $count ta akkaunt orqali yuborildi")
            }.onFailure { err ->
                _toastEvents.emit(err.message ?: "Yuborishda xato")
            }
        }
    }

    fun checkBotLive() {
        viewModelScope.launch {
            _isBusy.value = true
            val result = telegramManager.pingBotLive()
            _isBusy.value = false
            result.onSuccess { msg ->
                _toastEvents.emit(msg)
            }.onFailure { err ->
                _toastEvents.emit(err.message ?: "Bot tekshirilmadi")
            }
        }
    }

    fun captureSingleFrameNow() {
        viewModelScope.launch {
            if (!app.networkMonitor.checkCurrentConnectivity()) {
                _toastEvents.emit("Internet o'chirildi — ulanganda avtomatik tekshiriladi")
                return@launch
            }
            _isBusy.value = true
            val currentSettings = settingsRepo.getCurrentSettings()
            val capture = frameGrabber.captureLatestFrame(
                streamUrl = currentSettings.streamUrl,
                skipIfSameSegment = false
            )
            if (capture.bitmap != null) {
                val detection = runCatching {
                    ocrDetector.detectQrOnlyFromBitmap(capture.bitmap)
                }.getOrNull()

                val code = detection?.detectedCode
                val alreadySent = code != null && dao.isCodeAlreadySent(code)

                MonitorRuntimeState.updateFrameAnalysis(
                    bitmap = capture.bitmap,
                    bannerDetected = detection?.bannerDetected == true,
                    matchedKeywords = detection?.matchedKeywords ?: emptyList(),
                    detectedCode = code,
                    ocrText = detection?.fullText ?: "",
                    checkTimeMs = System.currentTimeMillis(),
                    bannerSummaryOverride = when {
                        code != null && alreadySent -> "QR kod ($code) avval yuborilgan — qayta yuborilmadi"
                        code != null -> "QR kod topildi: $code"
                        else -> "Yangi QR kod topilmadi"
                    }
                )

                if (code != null) {
                    if (alreadySent) {
                        _toastEvents.emit("Bu QR kod ($code) avval yuborilgan — qayta yuborilmadi")
                    } else {
                        val shotPath = frameGrabber.saveScreenshotToHistory(capture.bitmap)
                        dao.insertLog(
                            MonitorLogEntity(
                                level = LogLevel.SUCCESS,
                                tag = "QR Kod",
                                message = "Kadrdan QR kod aniqlandi: $code"
                            )
                        )
                        val sendRes = telegramManager.sendPromoCode(code, isManual = false, screenshotPath = shotPath)
                        sendRes.onSuccess {
                            _toastEvents.emit("QR kod topildi va yuborildi: $code")
                        }.onFailure { err ->
                            _toastEvents.emit("QR kod topildi ($code): ${err.message}")
                        }
                    }
                } else {
                    _toastEvents.emit("Kadr yangilandi — QR kod yo'q")
                }
            } else {
                _toastEvents.emit(capture.errorMessage ?: "Kadr olib bo'lmadi")
            }
            _isBusy.value = false
        }
    }

    fun analyzeLivePlayerBitmap(bitmap: Bitmap) {
        viewModelScope.launch {
            val detection = runCatching {
                ocrDetector.detectQrOnlyFromBitmap(bitmap)
            }.getOrNull()

            val code = detection?.detectedCode
            val alreadySent = code != null && dao.isCodeAlreadySent(code)

            MonitorRuntimeState.updateFrameAnalysis(
                bitmap = bitmap,
                bannerDetected = detection?.bannerDetected == true,
                matchedKeywords = detection?.matchedKeywords ?: emptyList(),
                detectedCode = code,
                ocrText = detection?.fullText ?: "",
                checkTimeMs = System.currentTimeMillis(),
                bannerSummaryOverride = when {
                    code != null && alreadySent -> "QR kod ($code) avval yuborilgan — qayta yuborilmadi"
                    code != null -> "QR kod topildi: $code"
                    else -> "Jonli kadrda QR kod yo'q"
                }
            )

            if (code != null) {
                if (alreadySent) {
                    _toastEvents.emit("Bu QR kod ($code) avval yuborilgan — qayta yuborilmadi")
                } else {
                    val shotPath = frameGrabber.saveScreenshotToHistory(bitmap)
                    dao.insertLog(
                        MonitorLogEntity(
                            level = LogLevel.SUCCESS,
                            tag = "QR Kod",
                            message = "Jonli videodan QR kod topildi: $code"
                        )
                    )
                    val res = telegramManager.sendPromoCode(code, isManual = false, screenshotPath = shotPath)
                    res.onSuccess {
                        _toastEvents.emit("QR kod topildi va botga yuborildi: $code")
                    }.onFailure {
                        _toastEvents.emit("QR kod topildi: $code (${it.message})")
                    }
                }
            } else {
                _toastEvents.emit("Jonli kadr tekshirildi — QR kod yo'q")
            }
        }
    }

    fun requestTelegramCode(phone: String) {
        viewModelScope.launch {
            _authErrorMessage.value = null
            _isBusy.value = true
            val res = telegramManager.requestAuthCode(phone)
            _isBusy.value = false
            res.onSuccess { accountId ->
                _selectedAccountIdForAuth.value = accountId
            }.onFailure { err ->
                val msg = err.message ?: "Kod so'rashda xato"
                _authErrorMessage.value = msg
                _toastEvents.emit(msg)
            }
        }
    }

    fun selectAccountForAuth(accountId: Long?) {
        _authErrorMessage.value = null
        _selectedAccountIdForAuth.value = accountId
    }

    fun connectWithCode(accountId: Long?, code: String, password: String) {
        viewModelScope.launch {
            _authErrorMessage.value = null
            val targetId = accountId ?: _selectedAccountIdForAuth.value ?: accounts.value.firstOrNull {
                it.status == AccountStatus.WAIT_CODE || it.status == AccountStatus.WAIT_PASSWORD
            }?.id
            if (targetId == null) {
                _authErrorMessage.value = "Avval telefon raqam kiriting"
                _toastEvents.emit("Avval telefon raqam kiriting")
                return@launch
            }
            _isBusy.value = true
            val res = telegramManager.submitVerificationCode(targetId, code, password)
            _isBusy.value = false
            res.onFailure { err ->
                val msg = err.message ?: "Tasdiqlashda xato"
                _authErrorMessage.value = msg
                _toastEvents.emit(msg)
            }
        }
    }

    fun reconnectAccount(accountId: Long) {
        viewModelScope.launch {
            _selectedAccountIdForAuth.value = accountId
            telegramManager.reconnectAccount(accountId)
            _toastEvents.emit("Qayta ulanish boshlandi")
        }
    }

    fun disconnectAccount(accountId: Long) {
        viewModelScope.launch {
            telegramManager.disconnectAccount(accountId)
            _toastEvents.emit("Sessiya uzildi")
        }
    }

    fun deleteAccount(accountId: Long) {
        viewModelScope.launch {
            if (_selectedAccountIdForAuth.value == accountId) {
                _selectedAccountIdForAuth.value = null
            }
            telegramManager.deleteAccount(accountId)
            _toastEvents.emit("Akkaunt o'chirildi")
        }
    }

    fun toggleAccountActive(accountId: Long, active: Boolean) {
        viewModelScope.launch {
            telegramManager.toggleAccountActive(accountId, active)
            if (active && !runtimeState.value.isServiceRunning) {
                MonitorForegroundService.start(app)
                _toastEvents.emit("Akkaunt yoqildi va kuzatuv avtomatik ishga tushdi")
            } else if (active) {
                _toastEvents.emit("Akkaunt yoqildi")
            } else {
                _toastEvents.emit("Akkaunt o'chirildi")
            }
        }
    }

    fun toggleAllAccounts(active: Boolean) {
        viewModelScope.launch {
            telegramManager.setAllConnectedAccountsActive(active)
            if (active && !runtimeState.value.isServiceRunning) {
                MonitorForegroundService.start(app)
                _toastEvents.emit("Barcha akkauntlar yoqildi va kuzatuv boshlandi")
            } else if (active) {
                _toastEvents.emit("Barcha akkauntlar yoqildi")
            } else {
                _toastEvents.emit("Barcha akkauntlar o'chirildi")
            }
        }
    }

    fun saveApiCredentials(apiIdRaw: String, apiHashRaw: String): String? {
        val parsedId = apiIdRaw.trim().toIntOrNull()
        val cleanedHash = apiHashRaw.trim()
        if (parsedId == null || parsedId <= 0) {
            return "API ID faqat raqamlardan iborat bo'lishi kerak"
        }
        if (cleanedHash.length < 16) {
            return "API Hash noto'g'ri yoki juda qisqa"
        }
        viewModelScope.launch {
            settingsRepo.saveApiCredentials(parsedId.toString(), cleanedHash)
            telegramManager.applyApiCredentialsToAllAccounts(parsedId, cleanedHash)
            _toastEvents.emit("API ID ($parsedId) va API Hash saqlandi")
        }
        return null
    }

    fun savePollInterval(seconds: Int) {
        viewModelScope.launch {
            settingsRepo.savePollInterval(seconds)
            _toastEvents.emit("Tekshiruv oralig'i: $seconds soniya")
        }
    }

    fun saveSettings(newSettings: AppSettings) {
        viewModelScope.launch {
            settingsRepo.saveSettings(newSettings)
            _toastEvents.emit("Sozlamalar saqlandi")
        }
    }

    fun clearLogs() {
        viewModelScope.launch {
            dao.clearLogs()
            _toastEvents.emit("Loglar tozalandi")
        }
    }

    fun clearHistory() {
        viewModelScope.launch {
            dao.clearSentCodes()
            _toastEvents.emit("Tarix tozalandi")
        }
    }

    fun isBatteryOptimizationIgnored(): Boolean {
        val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(app.packageName)
    }
}
