package com.example.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.GitApkApplication
import com.example.data.local.ApkRecordEntity
import com.example.engine.BuildPipelineState
import com.example.engine.SelectedLocalFile
import com.example.engine.UploadMode
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class BuildFormState(
    val mode: UploadMode = UploadMode.MOBILE_APP_APK,
    val username: String = "",
    val token: String = "",
    val repoName: String = "",
    val isPrivateRepo: Boolean = true,
    val selectedZipFile: SelectedLocalFile? = null,
    val selectedGeneralFiles: List<SelectedLocalFile> = emptyList(),
    val unpackZipInGeneralMode: Boolean = true,
    val validationError: String? = null
)

class GitApkViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as GitApkApplication
    private val settingsRepository = app.settingsRepository
    private val apkRepository = app.apkRepository
    private val pipelineManager = app.buildPipelineManager

    private val _formState = MutableStateFlow(BuildFormState())
    val formState: StateFlow<BuildFormState> = _formState.asStateFlow()

    val notificationsEnabled: StateFlow<Boolean> = settingsRepository.notificationsEnabledFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = true
        )

    val pipelineState: StateFlow<BuildPipelineState> = pipelineManager.state

    val apksList: StateFlow<List<ApkRecordEntity>> = apkRepository.allApks
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    private val _snackbarEvents = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val snackbarEvents: SharedFlow<String> = _snackbarEvents.asSharedFlow()

    private val _safExportRequest = MutableSharedFlow<ApkRecordEntity>(extraBufferCapacity = 4)
    val safExportRequest: SharedFlow<ApkRecordEntity> = _safExportRequest.asSharedFlow()

    init {
        viewModelScope.launch {
            val saved = settingsRepository.settingsFlow.first()
            _formState.update {
                it.copy(
                    username = saved.githubUsername,
                    token = saved.githubToken,
                    repoName = saved.lastRepoName,
                    isPrivateRepo = saved.isPrivateRepo
                )
            }
        }
    }

    fun onModeChanged(mode: UploadMode) {
        if (!pipelineState.value.isRunning) {
            _formState.update { it.copy(mode = mode, validationError = null) }
        }
    }

    fun onUsernameChanged(value: String) {
        _formState.update { it.copy(username = value, validationError = null) }
    }

    fun onTokenChanged(value: String) {
        _formState.update { it.copy(token = value, validationError = null) }
    }

    fun onRepoNameChanged(value: String) {
        _formState.update { it.copy(repoName = value, validationError = null) }
    }

    fun onPrivateRepoChanged(isPrivate: Boolean) {
        _formState.update { it.copy(isPrivateRepo = isPrivate) }
    }

    fun onUnpackZipChanged(unpack: Boolean) {
        _formState.update { it.copy(unpackZipInGeneralMode = unpack) }
    }

    fun onZipUriSelected(uri: Uri) {
        val file = resolveSelectedFile(uri, "project.zip")
        if (!file.displayName.endsWith(".zip", ignoreCase = true)) {
            _formState.update {
                it.copy(
                    validationError = "Iltimos, Mobil ilova rejimi uchun .zip loyiha faylini tanlang"
                )
            }
            return
        }
        _formState.update {
            it.copy(
                selectedZipFile = file,
                validationError = null
            )
        }
    }

    fun onGeneralFilesSelected(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val resolved = uris.mapIndexed { idx, uri ->
            resolveSelectedFile(uri, "file_${idx + 1}")
        }
        _formState.update {
            it.copy(
                selectedGeneralFiles = resolved,
                validationError = null
            )
        }
    }

    fun removeGeneralFile(uri: Uri) {
        _formState.update { state ->
            state.copy(selectedGeneralFiles = state.selectedGeneralFiles.filterNot { it.uri == uri })
        }
    }

    fun clearGeneralFiles() {
        _formState.update { it.copy(selectedGeneralFiles = emptyList()) }
    }

    private fun resolveSelectedFile(uri: Uri, fallbackName: String): SelectedLocalFile {
        var displayName = fallbackName
        var fileSize = 0L
        app.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (cursor.moveToFirst()) {
                if (nameIdx >= 0) displayName = cursor.getString(nameIdx) ?: displayName
                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) fileSize = cursor.getLong(sizeIdx)
            }
        }
        return SelectedLocalFile(
            uri = uri,
            displayName = displayName,
            sizeBytes = fileSize
        )
    }

    fun toggleNotifications(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setNotificationsEnabled(enabled)
            pipelineManager.onNotificationPreferenceChanged(enabled)
            val msg = if (enabled) {
                "Bildirishnomalar yoqildi"
            } else {
                "Bildirishnomalar o'chirildi — jarayon jimgina ishlaydi"
            }
            _snackbarEvents.tryEmit(msg)
        }
    }

    fun startPrimaryAction() {
        val form = _formState.value
        val username = form.username.trim()
        val token = form.token.trim()
        val repoName = form.repoName.trim()

        val commonError = when {
            username.isEmpty() -> "GitHub username kiriting"
            token.isEmpty() -> "GitHub token (parol) kiriting"
            repoName.isEmpty() -> "Repository nomini kiriting"
            !repoName.matches(Regex("^[a-zA-Z0-9._-]+$")) ->
                "Repository nomida faqat harf, raqam, '.', '-', '_' bo'lishi mumkin"
            else -> null
        }

        if (commonError != null) {
            _formState.update { it.copy(validationError = commonError) }
            return
        }

        when (form.mode) {
            UploadMode.MOBILE_APP_APK -> {
                val zipFile = form.selectedZipFile
                if (zipFile == null) {
                    _formState.update { it.copy(validationError = "Loyiha .zip faylini tanlang") }
                    return
                }
                pipelineManager.startMobileAppBuild(
                    usernameInput = username,
                    tokenInput = token,
                    repoNameInput = repoName,
                    isPrivateRepo = form.isPrivateRepo,
                    zipFile = zipFile
                )
            }

            UploadMode.GENERAL_FILES -> {
                if (form.selectedGeneralFiles.isEmpty()) {
                    _formState.update { it.copy(validationError = "Kamida bitta fayl tanlang") }
                    return
                }
                pipelineManager.startGeneralFilesUpload(
                    usernameInput = username,
                    tokenInput = token,
                    repoNameInput = repoName,
                    isPrivateRepo = form.isPrivateRepo,
                    selectedFiles = form.selectedGeneralFiles,
                    unpackZipFiles = form.unpackZipInGeneralMode
                )
            }
        }
    }

    fun cancelBuild() {
        pipelineManager.cancelBuild()
    }

    fun clearLogs() {
        pipelineManager.clearLogs()
    }

    fun downloadCompletedApk() {
        val record = pipelineState.value.completedApkRecord
            ?: apksList.value.firstOrNull { it.id == pipelineState.value.completedApkId }
        if (record != null) {
            downloadApk(record)
        } else {
            _snackbarEvents.tryEmit("APK topilmadi, Mening APKlarim bo'limini tekshiring")
        }
    }

    fun downloadApk(record: ApkRecordEntity) {
        viewModelScope.launch {
            val result = apkRepository.exportApkToDownloads(record)
            result.onSuccess { path ->
                _snackbarEvents.tryEmit("APK yuklab olindi: $path")
            }.onFailure { err ->
                if (err.message == "SAF_REQUIRED") {
                    _safExportRequest.tryEmit(record)
                } else {
                    _snackbarEvents.tryEmit(err.message ?: "APK ni saqlab bo'lmadi")
                }
            }
        }
    }

    fun completeSafExport(record: ApkRecordEntity, destinationUri: Uri) {
        viewModelScope.launch {
            val result = apkRepository.copyApkToUri(record, destinationUri)
            result.onSuccess {
                _snackbarEvents.tryEmit("APK muvaffaqiyatli saqlandi: ${record.fileName}")
            }.onFailure { err ->
                _snackbarEvents.tryEmit(err.message ?: "Saqlashda xatolik")
            }
        }
    }

    fun createShareIntent(record: ApkRecordEntity): Intent? {
        return apkRepository.createShareIntent(record)
    }

    fun deleteApk(record: ApkRecordEntity) {
        viewModelScope.launch {
            apkRepository.deleteApk(record)
            _snackbarEvents.tryEmit("${record.fileName} o'chirildi")
        }
    }
}
