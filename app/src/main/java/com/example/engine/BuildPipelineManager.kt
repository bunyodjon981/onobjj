package com.example.engine

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import androidx.core.content.ContextCompat
import com.example.data.local.ApkRecordEntity
import com.example.data.local.ApkRepository
import com.example.data.prefs.SettingsRepository
import com.example.data.remote.CreateCommitRequest
import com.example.data.remote.CreateReleaseRequest
import com.example.data.remote.CreateRepoRequest
import com.example.data.remote.CreateTreeRequest
import com.example.data.remote.GitHubApiService
import com.example.data.remote.GitHubClientFactory
import com.example.data.remote.GitHubRepoDto
import com.example.data.remote.GitTreeEntryRequest
import com.example.data.remote.PutContentRequest
import com.example.data.remote.ReleaseDto
import com.example.data.remote.UpdateRefRequest
import com.example.data.remote.WorkflowDispatchRequest
import com.example.service.ApkBuildForegroundService
import com.example.service.BuildNotificationHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import retrofit2.Response
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

enum class UploadMode {
    MOBILE_APP_APK,
    GENERAL_FILES
}

data class SelectedLocalFile(
    val uri: Uri,
    val displayName: String,
    val sizeBytes: Long
)

enum class BuildStage(val stepIndex: Int, val labelUz: String) {
    IDLE(0, "Tayyor"),
    AUTHENTICATING(1, "GitHub'ga ulanmoqda..."),
    CHECKING_REPO(2, "Repository yaratilmoqda..."),
    EXTRACTING_ZIP(3, "Fayllar tayyorlanmoqda..."),
    UPLOADING_FILES(4, "Fayllar GitHub'ga yuklanmoqda..."),
    TRIGGERING_WORKFLOW(5, "GitHub Actions ishga tushirilmoqda..."),
    BUILDING_APK(6, "APK yigʻilmoqda..."),
    DOWNLOADING_ARTIFACT(7, "Tayyor APK yuklab olinmoqda..."),
    EXTRACTING_APK(8, "APK arxivdan chiqarilmoqda..."),
    COMPLETED(9, "APK tayyor, yuklab oling!"),
    UPLOAD_COMPLETED(9, "Barcha fayllar yuklandi!"),
    ERROR(0, "Xatolik yuz berdi")
}

enum class LogLevel {
    INFO, STEP, SUCCESS, WARN, ERROR
}

data class TerminalLogEntry(
    val id: Long,
    val timestamp: String,
    val level: LogLevel,
    val message: String
)

data class BuildPipelineState(
    val mode: UploadMode = UploadMode.MOBILE_APP_APK,
    val stage: BuildStage = BuildStage.IDLE,
    val statusText: String = "",
    val progress: Float = 0f,
    val isRunning: Boolean = false,
    val logs: List<TerminalLogEntry> = emptyList(),
    val errorMessage: String? = null,
    val completedApkId: Long? = null,
    val completedApkRecord: ApkRecordEntity? = null,
    val completedFileName: String? = null,
    val repoHtmlUrl: String? = null,
    val uploadedFilesCount: Int = 0,
    val releaseAssetsCount: Int = 0
)

class BuildPipelineManager(
    private val context: Context,
    private val apkRepository: ApkRepository,
    private val settingsRepository: SettingsRepository,
    private val notificationHelper: BuildNotificationHelper
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeBuildJob: Job? = null
    private var logSequence = 0L

    @Volatile
    private var notificationsEnabledCache: Boolean = true

    init {
        scope.launch {
            settingsRepository.notificationsEnabledFlow.collect { enabled ->
                notificationsEnabledCache = enabled
            }
        }
    }

    private val _state = MutableStateFlow(BuildPipelineState())
    val state: StateFlow<BuildPipelineState> = _state.asStateFlow()

    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

    fun clearLogs() {
        if (!_state.value.isRunning) {
            _state.update {
                it.copy(
                    logs = emptyList(),
                    stage = BuildStage.IDLE,
                    statusText = "",
                    progress = 0f,
                    errorMessage = null,
                    completedApkId = null,
                    completedApkRecord = null,
                    completedFileName = null,
                    uploadedFilesCount = 0,
                    releaseAssetsCount = 0
                )
            }
        } else {
            _state.update { it.copy(logs = emptyList()) }
        }
    }

    fun onNotificationPreferenceChanged(enabled: Boolean) {
        if (!enabled) {
            stopForegroundServiceIfRunning()
            notificationHelper.cancelAll()
        } else {
            val current = _state.value
            if (current.isRunning) {
                startForegroundServiceIfAllowed()
                notificationHelper.updateProgressNotification(
                    enabled = true,
                    statusText = current.statusText.ifBlank { current.stage.labelUz },
                    progressPercent = (current.progress * 100).toInt(),
                    indeterminate = current.progress <= 0.02f
                )
            }
        }
    }

    fun cancelBuild() {
        activeBuildJob?.cancel()
        activeBuildJob = null
        appendLog(LogLevel.WARN, "Jarayon foydalanuvchi tomonidan bekor qilindi.")
        _state.update {
            it.copy(
                isRunning = false,
                stage = BuildStage.IDLE,
                statusText = "Bekor qilindi",
                progress = 0f
            )
        }
        stopForegroundServiceIfRunning()
        notificationHelper.cancelAll()
    }

    /**
     * Mode 1: Mobile App APK Builder (ZIP -> Create Repo -> Extract to Disk -> Stream Upload ->
     * Wait for GitHub Actions -> Auto-download & Unpack APK + Real Icon/Name -> Ready!)
     */
    fun startMobileAppBuild(
        usernameInput: String,
        tokenInput: String,
        repoNameInput: String,
        isPrivateRepo: Boolean,
        zipFile: SelectedLocalFile
    ) {
        if (_state.value.isRunning) return

        val cleanUsername = usernameInput.trim()
        val cleanToken = tokenInput.trim()
        val cleanRepo = repoNameInput.trim()

        activeBuildJob = scope.launch {
            var stagedWorkspace: StagedWorkspace? = null
            var tempArtifactZip: File? = null

            _state.value = BuildPipelineState(
                mode = UploadMode.MOBILE_APP_APK,
                stage = BuildStage.AUTHENTICATING,
                statusText = "GitHub'ga ulanmoqda...",
                progress = 0.03f,
                isRunning = true,
                logs = emptyList()
            )

            if (settingsRepository.isNotificationsEnabled()) {
                startForegroundServiceIfAllowed()
            }

            try {
                appendLog(LogLevel.STEP, "Mobil ilova (APK) yig'ish jarayoni boshlandi...")
                appendLog(
                    LogLevel.INFO,
                    "Tanlangan ZIP: ${zipFile.displayName} (${formatBytes(zipFile.sizeBytes)})"
                )

                settingsRepository.saveCredentials(
                    username = cleanUsername,
                    token = cleanToken,
                    repoName = cleanRepo,
                    isPrivate = isPrivateRepo
                )

                val api = GitHubClientFactory.createApiService(cleanToken)

                // 1. Authenticate
                val authedUser = authenticateUser(api)
                val effectiveOwner = cleanUsername.ifBlank { authedUser }
                appendLog(LogLevel.SUCCESS, "GitHub'ga ulandi: @$authedUser")

                // 2. Create or reuse repository FIRST
                val repoDto = ensureRepository(api, effectiveOwner, cleanRepo, isPrivateRepo)
                val branch = repoDto.defaultBranch.ifBlank { "main" }
                val repoUrl = repoDto.htmlUrl.ifBlank { "https://github.com/$effectiveOwner/$cleanRepo" }
                _state.update { it.copy(repoHtmlUrl = repoUrl) }

                // 3. Stream-extract ZIP directly to disk (ZERO RAM bloat, NO size cap!)
                updateStage(
                    BuildStage.EXTRACTING_ZIP,
                    "ZIP fayl diskka ochilmoqda...",
                    0.16f
                )
                stagedWorkspace = ZipProcessor.stageZipToDisk(
                    context = context,
                    zipUri = zipFile.uri,
                    isAndroidProject = true,
                    fallbackAppName = cleanRepo,
                    targetBranch = branch
                ) { count, bytes, currentName ->
                    updateStage(
                        BuildStage.EXTRACTING_ZIP,
                        "Ochilmoqda: $count ta fayl (${formatBytes(bytes)})",
                        0.16f + (0.06f * (count.coerceAtMost(200) / 200f))
                    )
                    if (count == 1 || count % 25 == 0) {
                        appendLog(
                            LogLevel.INFO,
                            "ZIP ochildi [$count]: $currentName (${formatBytes(bytes)})"
                        )
                    }
                }

                val appDisplayName = stagedWorkspace.detectedAppName ?: cleanRepo
                appendLog(
                    LogLevel.SUCCESS,
                    "ZIP to'liq ochildi: ${stagedWorkspace.files.size} ta fayl (${formatBytes(stagedWorkspace.totalBytes)})"
                )
                if (stagedWorkspace.injectedWorkflow) {
                    appendLog(
                        LogLevel.INFO,
                        "GitHub Actions avtomatik qo'shildi (.github/workflows/${stagedWorkspace.workflowFileName})"
                    )
                } else {
                    appendLog(
                        LogLevel.INFO,
                        "Loyihadagi mavjud workflow ishlatiladi: ${stagedWorkspace.workflowFileName}"
                    )
                }

                // 4. Separate regular Git files (<=45MB) and huge binaries (>45MB -> Release assets)
                val workflowFiles = stagedWorkspace.files.filter {
                    it.relativePath.startsWith(".github/workflows/")
                }
                val nonWorkflowFiles = stagedWorkspace.files.filterNot {
                    it.relativePath.startsWith(".github/workflows/")
                }
                val gitRepoFiles = nonWorkflowFiles.filter { it.sizeBytes <= GIT_BLOB_MAX_BYTES }
                val hugeBinaryFiles = nonWorkflowFiles.filter { it.sizeBytes > GIT_BLOB_MAX_BYTES }

                // 5. Ensure branch has initial commit
                var currentHeadSha = ensureBranchHeadCommit(api, effectiveOwner, cleanRepo, branch)
                var currentTreeSha = getCommitTreeSha(api, effectiveOwner, cleanRepo, currentHeadSha)
                appendLog(LogLevel.INFO, "Branch '$branch' tayyor (HEAD: ${currentHeadSha.take(7)})")

                // 6. Upload project files sequentially via disk-streaming with retry & incremental commits
                val totalToUpload = gitRepoFiles.size + workflowFiles.size
                var uploadedCount = 0
                val releaseAssetsCount = if (hugeBinaryFiles.isNotEmpty()) {
                    uploadHugeFilesToRelease(
                        api = api,
                        owner = effectiveOwner,
                        repo = cleanRepo,
                        token = cleanToken,
                        files = hugeBinaryFiles
                    )
                } else {
                    0
                }

                if (gitRepoFiles.isNotEmpty()) {
                    val result = uploadFilesStreamingToGit(
                        api = api,
                        owner = effectiveOwner,
                        repo = cleanRepo,
                        branch = branch,
                        files = gitRepoFiles,
                        initialHeadSha = currentHeadSha,
                        initialTreeSha = currentTreeSha,
                        progressStart = 0.23f,
                        progressSpan = 0.30f,
                        commitMessagePrefix = "Upload Android project via GitAPK",
                        totalCounterOffset = uploadedCount,
                        totalCounterGoal = totalToUpload
                    )
                    currentHeadSha = result.headSha
                    currentTreeSha = result.treeSha
                    uploadedCount += result.uploadedCount
                }

                // Commit workflow file(s) LAST so GitHub Actions triggers on the complete repo
                var newCommitSha = currentHeadSha
                if (workflowFiles.isNotEmpty()) {
                    val wfResult = uploadFilesStreamingToGit(
                        api = api,
                        owner = effectiveOwner,
                        repo = cleanRepo,
                        branch = branch,
                        files = workflowFiles,
                        initialHeadSha = currentHeadSha,
                        initialTreeSha = currentTreeSha,
                        progressStart = 0.53f,
                        progressSpan = 0.04f,
                        commitMessagePrefix = "Enable GitHub Actions APK build via GitAPK",
                        totalCounterOffset = uploadedCount,
                        totalCounterGoal = totalToUpload
                    )
                    newCommitSha = wfResult.headSha
                    uploadedCount += wfResult.uploadedCount
                }

                _state.update {
                    it.copy(
                        uploadedFilesCount = uploadedCount,
                        releaseAssetsCount = releaseAssetsCount
                    )
                }
                appendLog(
                    LogLevel.SUCCESS,
                    "Barcha $uploadedCount ta fayl GitHub'ga xatosiz yuklandi! Commit: ${newCommitSha.take(7)}"
                )

                // Release staged disk files now before polling GitHub Actions
                val workflowFileName = stagedWorkspace.workflowFileName
                stagedWorkspace.cleanup()
                stagedWorkspace = null

                // 7. Find & Poll GitHub Actions workflow run (with dispatch fallback!)
                updateStage(
                    BuildStage.TRIGGERING_WORKFLOW,
                    "GitHub Actions ishga tushishi kutilmoqda...",
                    0.58f
                )
                appendLog(LogLevel.STEP, "GitHub APK yig'ishni boshlashi kutilmoqda...")

                var runId: Long? = null
                var dispatchedFallback = false
                for (attempt in 1..28) {
                    if (!isActive) throw CancellationException()
                    val runsResp = executeWithRetry("workflow runs") {
                        api.listWorkflowRuns(effectiveOwner, cleanRepo, perPage = 15)
                    }
                    val matched = runsResp.body()?.workflowRuns?.firstOrNull {
                        it.headSha.equals(newCommitSha, ignoreCase = true)
                    }
                    if (matched != null) {
                        runId = matched.id
                        break
                    }
                    if (!dispatchedFallback && attempt == 4 && workflowFileName != null) {
                        dispatchedFallback = true
                        appendLog(LogLevel.INFO, "Workflow qo'lda ishga tushirilmoqda ($workflowFileName)...")
                        runCatching {
                            api.dispatchWorkflow(
                                owner = effectiveOwner,
                                repo = cleanRepo,
                                workflowFile = workflowFileName,
                                request = WorkflowDispatchRequest(ref = branch)
                            )
                        }
                    }
                    delay(3000)
                }

                val activeRunId = runId
                    ?: error("GitHub Actions workflow ishga tushmadi. Token 'workflow' ruxsatiga ega ekanligini tekshiring.")

                appendLog(LogLevel.SUCCESS, "GitHub APK yig'ishni boshladi (Run #$activeRunId)")
                updateStage(BuildStage.BUILDING_APK, "APK yigʻilmoqda...", 0.62f)

                val loggedSteps = mutableSetOf<String>()
                var finalConclusion: String? = null
                var pollIteration = 0

                while (isActive) {
                    val runResp = executeWithRetry("workflow status") {
                        api.getWorkflowRun(effectiveOwner, cleanRepo, activeRunId)
                    }
                    val runDto = runResp.body()
                    val jobsResp = runCatching {
                        api.getWorkflowJobs(effectiveOwner, cleanRepo, activeRunId)
                    }.getOrNull()
                    val jobs = jobsResp?.body()?.jobs.orEmpty()

                    for (job in jobs) {
                        for (step in job.steps) {
                            val startedKey = "${job.id}:${step.number}:started"
                            val doneKey = "${job.id}:${step.number}:${step.status}:${step.conclusion}"
                            if (step.status == "in_progress" && loggedSteps.add(startedKey)) {
                                appendLog(LogLevel.STEP, "▶ ${step.name}...")
                                val stepProg = (0.63f + (pollIteration * 0.01f)).coerceAtMost(0.86f)
                                updateStage(BuildStage.BUILDING_APK, "APK yigʻilmoqda: ${step.name}", stepProg)
                            } else if (step.status == "completed" && loggedSteps.add(doneKey)) {
                                val icon = when (step.conclusion) {
                                    "success" -> "✓"
                                    "skipped" -> "↷"
                                    else -> "✗"
                                }
                                val level = when (step.conclusion) {
                                    "success" -> LogLevel.SUCCESS
                                    "skipped" -> LogLevel.INFO
                                    else -> LogLevel.ERROR
                                }
                                appendLog(level, "$icon ${step.name} (${step.conclusion ?: "done"})")
                            }
                        }
                    }

                    if (runDto?.status == "completed") {
                        finalConclusion = runDto.conclusion
                        break
                    }

                    pollIteration++
                    delay(4500)
                }

                if (finalConclusion != "success") {
                    error("APK yig'ish muvaffaqiyatsiz tugadi (holat: ${finalConclusion ?: "unknown"}). Loyiha Gradle xatolarini tekshiring.")
                }

                appendLog(LogLevel.SUCCESS, "GitHub APK ni muvaffaqiyatli yaratdi!")

                // 8. Check artifact & download + auto-extract APK (handles ZIP-in-ZIP!)
                updateStage(
                    BuildStage.DOWNLOADING_ARTIFACT,
                    "Tayyor APK tekshirilmoqda va yuklanmoqda...",
                    0.88f
                )
                val artifactsResp = executeWithRetry("list artifacts") {
                    api.listRunArtifacts(effectiveOwner, cleanRepo, activeRunId)
                }
                val artifacts = artifactsResp.body()?.artifacts.orEmpty().filter { !it.expired }
                val targetArtifact = artifacts.firstOrNull {
                    it.name.contains("apk", ignoreCase = true)
                } ?: artifacts.firstOrNull()
                    ?: error("Yig'ilgan APK artifact topilmadi")

                appendLog(
                    LogLevel.INFO,
                    "Artifact topildi: ${targetArtifact.name} (${formatBytes(targetArtifact.sizeInBytes)})"
                )

                tempArtifactZip = File(context.cacheDir, "artifact_${activeRunId}.zip")
                GitHubClientFactory.downloadArtifactZip(
                    archiveDownloadUrl = targetArtifact.archiveDownloadUrl,
                    token = cleanToken,
                    destinationZipFile = tempArtifactZip
                ) { read, total ->
                    if (total > 0) {
                        val dlProg = 0.88f + (0.07f * read / total)
                        updateStage(
                            BuildStage.DOWNLOADING_ARTIFACT,
                            "APK yuklab olinmoqda (${(read * 100 / total).toInt()}%)...",
                            dlProg
                        )
                    }
                }
                appendLog(LogLevel.SUCCESS, "Artifact ZIP muvaffaqiyatli yuklab olindi")

                // 9. Extract APK (including nested ZIP-inside-ZIP!)
                updateStage(
                    BuildStage.EXTRACTING_APK,
                    "APK arxivdan ajratilmoqda va belgisi o'qilmoqda...",
                    0.96f
                )
                val apksDir = File(context.filesDir, "apks")
                val extractedApk = ZipProcessor.extractApkFromArtifactZip(
                    artifactZipFile = tempArtifactZip,
                    apkOutputDir = apksDir,
                    repoName = cleanRepo
                )
                tempArtifactZip.delete()
                tempArtifactZip = null

                // 10. Read real APK name & launcher icon PNG
                val iconsDir = File(context.filesDir, "apk_icons")
                val metadata = ApkMetadataExtractor.extract(
                    context = context,
                    apkFile = extractedApk.file,
                    fallbackName = appDisplayName,
                    iconOutputDir = iconsDir
                )
                appendLog(
                    LogLevel.SUCCESS,
                    "APK chiqarildi: ${metadata.appName} • ${extractedApk.fileName} (${formatBytes(extractedApk.sizeBytes)})"
                )

                // 11. Save to Mening APKlarim (Room DB)
                val newRecord = ApkRecordEntity(
                    appName = metadata.appName,
                    packageName = metadata.packageName,
                    appIconPath = metadata.iconPath,
                    repoName = cleanRepo,
                    ownerUsername = effectiveOwner,
                    fileName = extractedApk.fileName,
                    localFilePath = extractedApk.file.absolutePath,
                    fileSizeBytes = extractedApk.sizeBytes,
                    workflowRunId = activeRunId,
                    commitSha = newCommitSha,
                    branchName = branch
                )
                val insertedId = apkRepository.insertApk(newRecord)
                val savedRecord = newRecord.copy(id = insertedId)

                appendLog(
                    LogLevel.SUCCESS,
                    "APK tayyor, yuklab oling! 'Mening APKlarim' bo'limiga rasmi va nomi bilan qo'shildi."
                )

                _state.update {
                    it.copy(
                        stage = BuildStage.COMPLETED,
                        statusText = "APK tayyor, yuklab oling!",
                        progress = 1f,
                        isRunning = false,
                        completedApkId = insertedId,
                        completedApkRecord = savedRecord,
                        completedFileName = extractedApk.fileName
                    )
                }

                notificationHelper.showCompletedNotification(
                    enabled = settingsRepository.isNotificationsEnabled(),
                    repoName = metadata.appName,
                    apkFileName = extractedApk.fileName
                )
                stopForegroundServiceIfRunning()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                handlePipelineError(cleanRepo, e)
            } finally {
                stagedWorkspace?.cleanup()
                tempArtifactZip?.delete()
            }
        }
    }

    /**
     * Mode 2: Unlimited General File Uploader (ANY file type, ANY size / multi-GB,
     * optional ZIP unpacking — NO APK workflow injection and NO Gradle build!).
     */
    fun startGeneralFilesUpload(
        usernameInput: String,
        tokenInput: String,
        repoNameInput: String,
        isPrivateRepo: Boolean,
        selectedFiles: List<SelectedLocalFile>,
        unpackZipFiles: Boolean
    ) {
        if (_state.value.isRunning || selectedFiles.isEmpty()) return

        val cleanUsername = usernameInput.trim()
        val cleanToken = tokenInput.trim()
        val cleanRepo = repoNameInput.trim()

        activeBuildJob = scope.launch {
            val tempWorkDirs = mutableListOf<File>()
            _state.value = BuildPipelineState(
                mode = UploadMode.GENERAL_FILES,
                stage = BuildStage.AUTHENTICATING,
                statusText = "GitHub'ga ulanmoqda...",
                progress = 0.03f,
                isRunning = true,
                logs = emptyList()
            )

            if (settingsRepository.isNotificationsEnabled()) {
                startForegroundServiceIfAllowed()
            }

            try {
                val totalSelectedBytes = selectedFiles.sumOf { it.sizeBytes }
                appendLog(LogLevel.STEP, "Cheksiz fayl yuklash jarayoni boshlandi...")
                appendLog(
                    LogLevel.INFO,
                    "Tanlangan: ${selectedFiles.size} ta fayl (${formatBytes(totalSelectedBytes)})"
                )

                settingsRepository.saveCredentials(
                    username = cleanUsername,
                    token = cleanToken,
                    repoName = cleanRepo,
                    isPrivate = isPrivateRepo
                )

                val api = GitHubClientFactory.createApiService(cleanToken)

                // 1. Authenticate
                val authedUser = authenticateUser(api)
                val effectiveOwner = cleanUsername.ifBlank { authedUser }
                appendLog(LogLevel.SUCCESS, "GitHub'ga ulandi: @$authedUser")

                // 2. Create or reuse repository
                val repoDto = ensureRepository(api, effectiveOwner, cleanRepo, isPrivateRepo)
                val branch = repoDto.defaultBranch.ifBlank { "main" }
                val repoUrl = repoDto.htmlUrl.ifBlank { "https://github.com/$effectiveOwner/$cleanRepo" }
                _state.update { it.copy(repoHtmlUrl = repoUrl) }

                // 3. Stage files directly on disk (unpack ZIPs if enabled)
                updateStage(
                    BuildStage.EXTRACTING_ZIP,
                    "Fayllar xotirada tayyorlanmoqda...",
                    0.15f
                )

                val gitReadyFiles = mutableListOf<StagedProjectFile>()
                val hugeReleaseFiles = mutableListOf<StagedProjectFile>()
                val stagingRoot = File(context.cacheDir, "gitapk_upload_${UUID.randomUUID()}").apply {
                    mkdirs()
                }
                tempWorkDirs.add(stagingRoot)

                for (picked in selectedFiles) {
                    if (!isActive) throw CancellationException()
                    val isZip = picked.displayName.endsWith(".zip", ignoreCase = true)
                    if (isZip && unpackZipFiles) {
                        appendLog(LogLevel.STEP, "ZIP ochilmoqda: ${picked.displayName}...")
                        val workspace = ZipProcessor.stageZipToDisk(
                            context = context,
                            zipUri = picked.uri,
                            isAndroidProject = false,
                            fallbackAppName = cleanRepo,
                            targetBranch = branch
                        ) { count, bytes, currentName ->
                            updateStage(
                                BuildStage.EXTRACTING_ZIP,
                                "ZIP ochilmoqda: $count ta fayl (${formatBytes(bytes)})",
                                0.17f
                            )
                            if (count == 1 || count % 30 == 0) {
                                appendLog(LogLevel.INFO, "[$count] $currentName")
                            }
                        }
                        tempWorkDirs.add(workspace.sessionDir)
                        workspace.files.forEach { sf ->
                            if (sf.sizeBytes > GIT_BLOB_MAX_BYTES) {
                                hugeReleaseFiles.add(sf)
                            } else {
                                gitReadyFiles.add(sf)
                            }
                        }
                        appendLog(
                            LogLevel.SUCCESS,
                            "${picked.displayName} ochildi: ${workspace.files.size} ta fayl"
                        )
                    } else {
                        val safeName = sanitizeFlatFileName(picked.displayName)
                        val destFile = File(stagingRoot, safeName)
                        appendLog(LogLevel.INFO, "Oqimli nusxalanmoqda: $safeName...")
                        val copiedBytes = ZipProcessor.copyUriToDiskFile(
                            context = context,
                            uri = picked.uri,
                            destFile = destFile
                        ) { bytesCopied ->
                            updateStage(
                                BuildStage.EXTRACTING_ZIP,
                                "Tayyorlanmoqda: $safeName (${formatBytes(bytesCopied)})",
                                0.18f
                            )
                        }
                        val staged = StagedProjectFile(
                            relativePath = safeName,
                            diskFile = destFile,
                            isExecutable = safeName.endsWith(".sh"),
                            sizeBytes = copiedBytes
                        )
                        if (copiedBytes > GIT_BLOB_MAX_BYTES) {
                            hugeReleaseFiles.add(staged)
                        } else {
                            gitReadyFiles.add(staged)
                        }
                    }
                }

                // 4. Upload small/normal files (<=45 MB) into Git repo tree via streaming blobs
                var gitUploaded = 0
                if (gitReadyFiles.isNotEmpty()) {
                    val headSha = ensureBranchHeadCommit(api, effectiveOwner, cleanRepo, branch)
                    val treeSha = getCommitTreeSha(api, effectiveOwner, cleanRepo, headSha)
                    val res = uploadFilesStreamingToGit(
                        api = api,
                        owner = effectiveOwner,
                        repo = cleanRepo,
                        branch = branch,
                        files = gitReadyFiles,
                        initialHeadSha = headSha,
                        initialTreeSha = treeSha,
                        progressStart = 0.22f,
                        progressSpan = if (hugeReleaseFiles.isEmpty()) 0.76f else 0.38f,
                        commitMessagePrefix = "Upload files via GitAPK",
                        totalCounterOffset = 0,
                        totalCounterGoal = gitReadyFiles.size
                    )
                    gitUploaded = res.uploadedCount
                }

                // 5. Upload huge files (>45 MB, up to multi-GB) directly via GitHub Release Assets
                var releaseUploaded = 0
                if (hugeReleaseFiles.isNotEmpty()) {
                    releaseUploaded = uploadHugeFilesToRelease(
                        api = api,
                        owner = effectiveOwner,
                        repo = cleanRepo,
                        token = cleanToken,
                        files = hugeReleaseFiles,
                        progressStart = if (gitReadyFiles.isEmpty()) 0.22f else 0.62f,
                        progressSpan = if (gitReadyFiles.isEmpty()) 0.76f else 0.36f
                    )
                }

                val totalSummary = "$gitUploaded ta repo fayli" +
                    if (releaseUploaded > 0) ", $releaseUploaded ta katta fayl (Release)" else ""
                appendLog(
                    LogLevel.SUCCESS,
                    "Yuklash muvaffaqiyatli yakunlandi! ($totalSummary)"
                )

                _state.update {
                    it.copy(
                        stage = BuildStage.UPLOAD_COMPLETED,
                        statusText = "Barcha fayllar yuklandi! ($totalSummary)",
                        progress = 1f,
                        isRunning = false,
                        uploadedFilesCount = gitUploaded,
                        releaseAssetsCount = releaseUploaded
                    )
                }

                notificationHelper.showUploadCompletedNotification(
                    enabled = settingsRepository.isNotificationsEnabled(),
                    repoName = cleanRepo,
                    summary = totalSummary
                )
                stopForegroundServiceIfRunning()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                handlePipelineError(cleanRepo, e)
            } finally {
                tempWorkDirs.forEach { dir -> runCatching { dir.deleteRecursively() } }
            }
        }
    }

    private data class GitUploadBatchResult(
        val headSha: String,
        val treeSha: String,
        val uploadedCount: Int
    )

    /**
     * Streams files sequentially from disk via createBlobStreaming (zero RAM bloat!),
     * commits in safe batches (every 150 files) so progress is preserved and GitHub
     * never rejects oversized trees.
     */
    private suspend fun uploadFilesStreamingToGit(
        api: GitHubApiService,
        owner: String,
        repo: String,
        branch: String,
        files: List<StagedProjectFile>,
        initialHeadSha: String,
        initialTreeSha: String,
        progressStart: Float,
        progressSpan: Float,
        commitMessagePrefix: String,
        totalCounterOffset: Int,
        totalCounterGoal: Int
    ): GitUploadBatchResult {
        var currentHeadSha = initialHeadSha
        var currentTreeSha = initialTreeSha
        val pendingEntries = mutableListOf<GitTreeEntryRequest>()
        var uploadedHere = 0

        val goal = totalCounterGoal.coerceAtLeast(1)

        for (file in files) {
            if (!file.diskFile.exists()) continue

            val blobBody = GitHubClientFactory.createStreamingBlobRequestBody(file.diskFile)
            val blobResp = executeWithRetry("upload ${file.relativePath}") {
                api.createBlobStreaming(
                    owner = owner,
                    repo = repo,
                    body = blobBody
                )
            }
            val blobSha = blobResp.body()?.sha
                ?: error("${file.relativePath} faylini yuklashda xato (HTTP ${blobResp.code()})")

            pendingEntries.add(
                GitTreeEntryRequest(
                    path = file.relativePath,
                    mode = if (file.isExecutable) "100755" else "100644",
                    type = "blob",
                    sha = blobSha
                )
            )
            uploadedHere++
            val overallIndex = totalCounterOffset + uploadedHere
            val prog = progressStart + (progressSpan * overallIndex / goal)
            updateStage(
                BuildStage.UPLOADING_FILES,
                "Yuklanmoqda ($overallIndex/$goal): ${file.relativePath}",
                prog.coerceIn(0f, 0.99f)
            )
            if (uploadedHere == 1 || uploadedHere % 10 == 0 || uploadedHere == files.size || file.sizeBytes > 2_000_000L) {
                appendLog(
                    LogLevel.INFO,
                    "[$overallIndex/$goal] Yuklandi: ${file.relativePath} (${formatBytes(file.sizeBytes)})"
                )
            }

            // Flush commit in batches to keep trees fast and prevent lost progress
            if (pendingEntries.size >= TREE_COMMIT_BATCH_SIZE) {
                val (newHead, newTree) = commitTreeBatch(
                    api = api,
                    owner = owner,
                    repo = repo,
                    branch = branch,
                    baseTreeSha = currentTreeSha,
                    parentCommitSha = currentHeadSha,
                    entries = pendingEntries,
                    message = "$commitMessagePrefix (batch $overallIndex/$goal)"
                )
                currentHeadSha = newHead
                currentTreeSha = newTree
                pendingEntries.clear()
                appendLog(LogLevel.INFO, "Oraliq commit saqlandi (${currentHeadSha.take(7)})")
            }
        }

        if (pendingEntries.isNotEmpty()) {
            val (newHead, newTree) = commitTreeBatch(
                api = api,
                owner = owner,
                repo = repo,
                branch = branch,
                baseTreeSha = currentTreeSha,
                parentCommitSha = currentHeadSha,
                entries = pendingEntries,
                message = commitMessagePrefix
            )
            currentHeadSha = newHead
            currentTreeSha = newTree
            pendingEntries.clear()
        }

        return GitUploadBatchResult(
            headSha = currentHeadSha,
            treeSha = currentTreeSha,
            uploadedCount = uploadedHere
        )
    }

    private suspend fun commitTreeBatch(
        api: GitHubApiService,
        owner: String,
        repo: String,
        branch: String,
        baseTreeSha: String,
        parentCommitSha: String,
        entries: List<GitTreeEntryRequest>,
        message: String
    ): Pair<String, String> {
        val treeResp = executeWithRetry("create tree") {
            api.createTree(
                owner = owner,
                repo = repo,
                request = CreateTreeRequest(baseTree = baseTreeSha, tree = entries)
            )
        }
        val newTreeSha = treeResp.body()?.sha
            ?: error("Git Tree yaratishda xato (HTTP ${treeResp.code()})")

        val commitResp = executeWithRetry("create commit") {
            api.createCommit(
                owner = owner,
                repo = repo,
                request = CreateCommitRequest(
                    message = message,
                    tree = newTreeSha,
                    parents = listOf(parentCommitSha)
                )
            )
        }
        val newCommitSha = commitResp.body()?.sha
            ?: error("Git Commit yaratishda xato (HTTP ${commitResp.code()})")

        val patchResp = executeWithRetry("update branch ref") {
            api.updateBranchRef(
                owner = owner,
                repo = repo,
                branch = branch,
                request = UpdateRefRequest(sha = newCommitSha, force = true)
            )
        }
        if (!patchResp.isSuccessful) {
            error("Branch '$branch' yangilashda xato (HTTP ${patchResp.code()})")
        }
        return newCommitSha to newTreeSha
    }

    /**
     * Streams huge files (>45 MB) directly to GitHub Releases assets (no Base64, ~32 KB RAM!).
     * Automatically splits any single file larger than 1.8 GB into `.part001`, `.part002`, ...
     * so multi-GB files upload cleanly without hitting GitHub's 2 GB per-asset cap.
     */
    private suspend fun uploadHugeFilesToRelease(
        api: GitHubApiService,
        owner: String,
        repo: String,
        token: String,
        files: List<StagedProjectFile>,
        progressStart: Float = 0.50f,
        progressSpan: Float = 0.10f
    ): Int {
        appendLog(
            LogLevel.STEP,
            "Katta fayllar (${files.size} ta) GitHub Releases orqali cheksiz oqimda yuklanmoqda..."
        )
        val tag = "gitapk-files"
        val release = getOrCreateRelease(api, owner, repo, tag)
        val existingAssets = runCatching {
            api.listReleaseAssets(owner, repo, release.id).body().orEmpty()
        }.getOrDefault(emptyList()).toMutableList()

        val totalBytesAll = files.sumOf { it.sizeBytes }.coerceAtLeast(1L)
        var bytesDoneBeforeCurrent = 0L
        var assetsUploaded = 0

        for (file in files) {
            val fileSize = file.sizeBytes
            val baseAssetName = sanitizeReleaseAssetName(file.relativePath)

            if (fileSize <= RELEASE_PART_MAX_BYTES) {
                deleteExistingAssetIfPresent(api, owner, repo, existingAssets, baseAssetName)
                appendLog(
                    LogLevel.INFO,
                    "Katta fayl yuklanmoqda: $baseAssetName (${formatBytes(fileSize)})"
                )
                GitHubClientFactory.uploadReleaseAssetStreaming(
                    uploadUrlTemplate = release.uploadUrl,
                    assetName = baseAssetName,
                    token = token,
                    sourceFile = file.diskFile
                ) { sent, total ->
                    val globalProg = progressStart + (progressSpan * (bytesDoneBeforeCurrent + sent) / totalBytesAll)
                    val pct = if (total > 0) (sent * 100 / total).toInt() else 0
                    updateStage(
                        BuildStage.UPLOADING_FILES,
                        "Katta fayl: $baseAssetName ($pct% • ${formatBytes(sent)}/${formatBytes(total)})",
                        globalProg.coerceIn(0f, 0.99f)
                    )
                }
                bytesDoneBeforeCurrent += fileSize
                assetsUploaded++
                appendLog(LogLevel.SUCCESS, "Yuklandi (Release): $baseAssetName")
            } else {
                // Split multi-GB file cleanly on the fly into 1.8 GB slices
                val partCount = ((fileSize + RELEASE_PART_MAX_BYTES - 1L) / RELEASE_PART_MAX_BYTES).toInt()
                appendLog(
                    LogLevel.INFO,
                    "$baseAssetName (${formatBytes(fileSize)}) $partCount qismga bo'linib yuklanmoqda..."
                )
                for (partIndex in 0 until partCount) {
                    val offset = partIndex * RELEASE_PART_MAX_BYTES
                    val partLen = minOf(RELEASE_PART_MAX_BYTES, fileSize - offset)
                    val partName = "${baseAssetName}.part${String.format(Locale.US, "%03d", partIndex + 1)}"
                    deleteExistingAssetIfPresent(api, owner, repo, existingAssets, partName)
                    GitHubClientFactory.uploadReleaseAssetStreaming(
                        uploadUrlTemplate = release.uploadUrl,
                        assetName = partName,
                        token = token,
                        sourceFile = file.diskFile,
                        offset = offset,
                        length = partLen
                    ) { sent, total ->
                        val globalProg = progressStart + (progressSpan * (bytesDoneBeforeCurrent + sent) / totalBytesAll)
                        val pct = if (total > 0) (sent * 100 / total).toInt() else 0
                        updateStage(
                            BuildStage.UPLOADING_FILES,
                            "Qism ${partIndex + 1}/$partCount: $partName ($pct%)",
                            globalProg.coerceIn(0f, 0.99f)
                        )
                    }
                    bytesDoneBeforeCurrent += partLen
                    assetsUploaded++
                    appendLog(LogLevel.SUCCESS, "Yuklandi: $partName (${formatBytes(partLen)})")
                }
            }
        }
        return assetsUploaded
    }

    private suspend fun getOrCreateRelease(
        api: GitHubApiService,
        owner: String,
        repo: String,
        tag: String
    ): ReleaseDto {
        val existingResp = api.getReleaseByTag(owner, repo, tag)
        if (existingResp.isSuccessful && existingResp.body() != null) {
            return existingResp.body()!!
        }
        val createResp = executeWithRetry("create release") {
            api.createRelease(
                owner = owner,
                repo = repo,
                request = CreateReleaseRequest(
                    tagName = tag,
                    name = "GitAPK Files",
                    body = "Large files uploaded via GitAPK streaming uploader."
                )
            )
        }
        return createResp.body()
            ?: error("Katta fayllar uchun Release yaratib bo'lmadi (HTTP ${createResp.code()})")
    }

    private suspend fun deleteExistingAssetIfPresent(
        api: GitHubApiService,
        owner: String,
        repo: String,
        existingAssets: MutableList<com.example.data.remote.ReleaseAssetDto>,
        assetName: String
    ) {
        val existing = existingAssets.firstOrNull { it.name == assetName }
        if (existing != null) {
            runCatching { api.deleteReleaseAsset(owner, repo, existing.id) }
            existingAssets.remove(existing)
        }
    }

    private suspend fun authenticateUser(api: GitHubApiService): String {
        updateStage(BuildStage.AUTHENTICATING, "GitHub hisob tekshirilmoqda...", 0.06f)
        val userResp = executeWithRetry("authenticate") { api.getAuthenticatedUser() }
        if (!userResp.isSuccessful || userResp.body() == null) {
            error("GitHub autentifikatsiya xatosi (HTTP ${userResp.code()}). Token va username ni tekshiring.")
        }
        return userResp.body()!!.login
    }

    private suspend fun ensureRepository(
        api: GitHubApiService,
        owner: String,
        repoName: String,
        isPrivate: Boolean
    ): GitHubRepoDto {
        updateStage(BuildStage.CHECKING_REPO, "Repository tekshirilmoqda: $owner/$repoName", 0.12f)
        val existingResp = executeWithRetry("check repository") { api.getRepository(owner, repoName) }
        return if (existingResp.isSuccessful && existingResp.body() != null) {
            appendLog(LogLevel.INFO, "Mavjud repository topildi: $owner/$repoName")
            existingResp.body()!!
        } else if (existingResp.code() == 404) {
            appendLog(LogLevel.STEP, "Yangi repository yaratilmoqda: $repoName (private=$isPrivate)...")
            val createResp = executeWithRetry("create repository") {
                api.createRepository(
                    CreateRepoRequest(
                        name = repoName,
                        description = "Uploaded and managed with GitAPK",
                        private = isPrivate,
                        autoInit = true
                    )
                )
            }
            if (!createResp.isSuccessful || createResp.body() == null) {
                val errMsg = createResp.errorBody()?.string()?.take(200) ?: "HTTP ${createResp.code()}"
                error("Repository yaratib bo'lmadi: $errMsg")
            }
            val created = createResp.body()!!
            appendLog(LogLevel.SUCCESS, "Repository yaratildi: ${created.fullName}")
            delay(1500)
            created
        } else {
            error("Repository tekshirishda xato (HTTP ${existingResp.code()})")
        }
    }

    private suspend fun ensureBranchHeadCommit(
        api: GitHubApiService,
        owner: String,
        repo: String,
        branch: String
    ): String {
        val refResp = api.getBranchRef(owner, repo, branch)
        if (refResp.isSuccessful && refResp.body() != null) {
            return refResp.body()!!.obj.sha
        }
        appendLog(LogLevel.INFO, "Bo'sh repository initsializatsiya qilinmoqda...")
        val readmeBase64 = Base64.encodeToString(
            "# $repo\nInitialized by GitAPK".toByteArray(),
            Base64.NO_WRAP
        )
        val initResp = executeWithRetry("init readme") {
            api.putFileContent(
                owner = owner,
                repo = repo,
                path = "README.md",
                request = PutContentRequest(
                    message = "Initial commit by GitAPK",
                    content = readmeBase64
                )
            )
        }
        if (!initResp.isSuccessful) {
            error("Bo'sh repository ni ishga tushirib bo'lmadi (HTTP ${initResp.code()})")
        }
        delay(1200)
        val newRefResp = executeWithRetry("branch ref") { api.getBranchRef(owner, repo, branch) }
        return newRefResp.body()?.obj?.sha
            ?: error("Repository branch ($branch) SHA olinmadi")
    }

    private suspend fun getCommitTreeSha(
        api: GitHubApiService,
        owner: String,
        repo: String,
        commitSha: String
    ): String {
        val resp = executeWithRetry("get commit tree") { api.getCommit(owner, repo, commitSha) }
        return resp.body()?.tree?.sha
            ?: error("Commit tree SHA olinmadi (HTTP ${resp.code()})")
    }

    private suspend fun <T> executeWithRetry(
        label: String,
        maxAttempts: Int = 4,
        block: suspend () -> Response<T>
    ): Response<T> {
        var lastException: Exception? = null
        for (attempt in 1..maxAttempts) {
            try {
                val resp = block()
                val code = resp.code()
                if (resp.isSuccessful || code == 404 || code == 401 || code == 422) {
                    return resp
                }
                if (code == 429 || code == 403 || code in 500..599) {
                    if (attempt < maxAttempts) {
                        val retryAfterSec = resp.headers()["Retry-After"]?.toLongOrNull()
                        val waitMs = if (retryAfterSec != null) {
                            (retryAfterSec * 1000L).coerceIn(2000L, 60_000L)
                        } else {
                            2000L * attempt * attempt
                        }
                        appendLog(
                            LogLevel.WARN,
                            "Qayta urinilmoqda ($label, HTTP $code, ${waitMs / 1000}s)..."
                        )
                        delay(waitMs)
                        continue
                    }
                }
                return resp
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                lastException = e
                if (attempt < maxAttempts) {
                    val waitMs = 1500L * attempt
                    appendLog(LogLevel.WARN, "Tarmoq uzildi ($label), qayta urinilmoqda...")
                    delay(waitMs)
                }
            }
        }
        throw lastException ?: IOException("Tarmoq xatosi: $label")
    }

    private suspend fun handlePipelineError(repoName: String, e: Exception) {
        val message = e.message ?: "Noma'lum xatolik yuz berdi"
        appendLog(LogLevel.ERROR, "XATO: $message")
        _state.update {
            it.copy(
                stage = BuildStage.ERROR,
                statusText = message,
                isRunning = false,
                errorMessage = message
            )
        }
        notificationHelper.showErrorNotification(
            enabled = settingsRepository.isNotificationsEnabled(),
            repoName = repoName.ifBlank { "GitAPK" },
            errorMessage = message
        )
        stopForegroundServiceIfRunning()
    }

    private fun updateStage(stage: BuildStage, statusText: String, progress: Float) {
        _state.update {
            it.copy(
                stage = stage,
                statusText = statusText,
                progress = progress.coerceIn(0f, 1f)
            )
        }
        notificationHelper.updateProgressNotification(
            enabled = notificationsEnabledCache,
            statusText = statusText,
            progressPercent = (progress * 100).toInt(),
            indeterminate = progress <= 0.05f
        )
    }

    private fun appendLog(level: LogLevel, message: String) {
        val entry = TerminalLogEntry(
            id = ++logSequence,
            timestamp = timeFormat.format(Date()),
            level = level,
            message = message
        )
        _state.update { current ->
            val updated = (current.logs + entry).takeLast(500)
            current.copy(logs = updated)
        }
    }

    private fun startForegroundServiceIfAllowed() {
        runCatching {
            val intent = Intent(context, ApkBuildForegroundService::class.java)
            ContextCompat.startForegroundService(context, intent)
        }
    }

    private fun stopForegroundServiceIfRunning() {
        runCatching {
            val intent = Intent(context, ApkBuildForegroundService::class.java)
            context.stopService(intent)
        }
    }

    private fun sanitizeFlatFileName(name: String): String {
        return name.replace('/', '_').replace('\\', '_').trim().ifBlank { "file_${System.currentTimeMillis()}" }
    }

    private fun sanitizeReleaseAssetName(relativePath: String): String {
        return relativePath
            .replace('/', '_')
            .replace('\\', '_')
            .replace(Regex("[^a-zA-Z0-9._-]"), "_")
            .ifBlank { "asset_${System.currentTimeMillis()}" }
    }

    companion object {
        private const val GIT_BLOB_MAX_BYTES = 45L * 1024L * 1024L
        private const val RELEASE_PART_MAX_BYTES = 1_800L * 1024L * 1024L
        private const val TREE_COMMIT_BATCH_SIZE = 150

        fun formatBytes(bytes: Long): String {
            return when {
                bytes < 1024L -> "$bytes B"
                bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
                bytes < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
                else -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
            }
        }
    }
}
