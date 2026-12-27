package com.example.engine

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.UUID
import java.util.zip.ZipInputStream

data class StagedProjectFile(
    val relativePath: String,
    val diskFile: File,
    val isExecutable: Boolean,
    val sizeBytes: Long
)

data class StagedWorkspace(
    val sessionDir: File,
    val files: List<StagedProjectFile>,
    val detectedAppName: String?,
    val injectedWorkflow: Boolean,
    val workflowFileName: String?,
    val totalBytes: Long
) {
    fun cleanup() {
        runCatching { sessionDir.deleteRecursively() }
    }
}

data class ExtractedApkResult(
    val file: File,
    val fileName: String,
    val sizeBytes: Long
)

object ZipProcessor {

    private const val STREAM_BUFFER_SIZE = 32 * 1024
    private const val WORKFLOW_FILE_NAME = "android-apk.yml"
    private const val WORKFLOW_PATH = ".github/workflows/$WORKFLOW_FILE_NAME"
    private const val MAX_NESTED_ZIP_DEPTH = 3

    private val projectIgnoredPrefixes = listOf(
        ".git/",
        ".gradle/",
        ".idea/",
        "build/",
        "app/build/",
        "captures/",
        "__MACOSX/"
    )

    private val projectIgnoredExactFiles = setOf(
        ".DS_Store",
        "Thumbs.db",
        "local.properties"
    )

    private val generalIgnoredPrefixes = listOf(
        "__MACOSX/"
    )

    private val generalIgnoredExactFiles = setOf(
        ".DS_Store",
        "Thumbs.db"
    )

    /**
     * Streams a ZIP archive directly to disk without holding file contents in RAM.
     * Supports arbitrarily large ZIPs (180 MB, 500 MB, multi-GB) with no size or entry cap.
     */
    fun stageZipToDisk(
        context: Context,
        zipUri: Uri,
        isAndroidProject: Boolean,
        fallbackAppName: String,
        targetBranch: String,
        onProgress: (filesExtracted: Int, totalBytes: Long, currentName: String) -> Unit = { _, _, _ -> }
    ): StagedWorkspace {
        val sessionDir = File(context.cacheDir, "gitapk_staging/${UUID.randomUUID()}").apply {
            mkdirs()
        }

        // First lightweight pass: extract straight to disk using raw sanitized entry paths
        val extractedPaths = mutableListOf<String>()
        var totalBytes = 0L
        var lastProgressMs = 0L
        val canonicalBase = sessionDir.canonicalPath + File.separator

        val ignoredPrefixes = if (isAndroidProject) projectIgnoredPrefixes else generalIgnoredPrefixes
        val ignoredExact = if (isAndroidProject) projectIgnoredExactFiles else generalIgnoredExactFiles

        try {
            val inputStream = context.contentResolver.openInputStream(zipUri)
                ?: error("Tanlangan ZIP faylni ochib bo'lmadi")

            ZipInputStream(inputStream.buffered(STREAM_BUFFER_SIZE)).use { zis ->
                val buffer = ByteArray(STREAM_BUFFER_SIZE)
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (!entry.isDirectory) {
                        val sanitized = sanitizeRelativePath(entry.name)
                        if (sanitized != null && shouldKeepEntry(sanitized, ignoredPrefixes, ignoredExact)) {
                            val outFile = File(sessionDir, sanitized)
                            if (!outFile.canonicalPath.startsWith(canonicalBase)) {
                                error("Xavfli ZIP yo'li aniqlandi: $sanitized")
                            }
                            outFile.parentFile?.mkdirs()
                            var fileBytes = 0L
                            FileOutputStream(outFile).use { fos ->
                                while (true) {
                                    val read = zis.read(buffer)
                                    if (read == -1) break
                                    fos.write(buffer, 0, read)
                                    fileBytes += read
                                    totalBytes += read
                                }
                            }
                            extractedPaths.add(sanitized)
                            val now = System.currentTimeMillis()
                            if (extractedPaths.size == 1 || now - lastProgressMs >= 250L) {
                                lastProgressMs = now
                                onProgress(extractedPaths.size, totalBytes, sanitized)
                            }
                        }
                    }
                    zis.closeEntry()
                }
            }

            if (extractedPaths.isEmpty()) {
                error("ZIP fayl bo'sh yoki yuklash uchun mos fayl topilmadi")
            }

            // Detect common single root folder (e.g., "my-app/app/build.gradle.kts")
            val commonRootPrefix = detectCommonRootPrefix(extractedPaths)

            var detectedAppName: String? = null
            var existingWorkflowFile: String? = null
            val stagedFiles = mutableListOf<StagedProjectFile>()

            for (rawPath in extractedPaths) {
                val cleanRelPath = if (commonRootPrefix != null) {
                    rawPath.removePrefix(commonRootPrefix)
                } else {
                    rawPath
                }

                // Re-apply ignore check after stripping common root folder
                if (!shouldKeepEntry(cleanRelPath, ignoredPrefixes, ignoredExact)) {
                    continue
                }

                val diskFile = File(sessionDir, rawPath)
                if (!diskFile.exists()) continue

                if (isAndroidProject) {
                    if (cleanRelPath == "settings.gradle.kts" || cleanRelPath == "settings.gradle") {
                        if (diskFile.length() < 256 * 1024L) {
                            detectedAppName = parseRootProjectName(diskFile.readText(Charsets.UTF_8)) ?: detectedAppName
                        }
                    } else if (cleanRelPath == "app/src/main/res/values/strings.xml") {
                        if (diskFile.length() < 256 * 1024L) {
                            detectedAppName = parseAppNameFromStrings(diskFile.readText(Charsets.UTF_8)) ?: detectedAppName
                        }
                    }
                    if (cleanRelPath.startsWith(".github/workflows/") &&
                        (cleanRelPath.endsWith(".yml") || cleanRelPath.endsWith(".yaml"))
                    ) {
                        existingWorkflowFile = cleanRelPath.substringAfterLast('/')
                    }
                }

                val isExec = cleanRelPath == "gradlew" || cleanRelPath.endsWith(".sh")
                stagedFiles.add(
                    StagedProjectFile(
                        relativePath = cleanRelPath,
                        diskFile = diskFile,
                        isExecutable = isExec,
                        sizeBytes = diskFile.length()
                    )
                )
            }

            if (stagedFiles.isEmpty()) {
                error("ZIP ichida yuklash uchun loyiha fayllari topilmadi")
            }

            var injectedWorkflow = false
            var workflowFileName = existingWorkflowFile

            if (isAndroidProject && existingWorkflowFile == null) {
                val wfFile = File(sessionDir, "__gitapk_injected__/$WORKFLOW_FILE_NAME").apply {
                    parentFile?.mkdirs()
                }
                val yaml = buildAndroidWorkflowYaml(
                    artifactName = sanitizeArtifactName(fallbackAppName),
                    branch = targetBranch
                )
                wfFile.writeText(yaml, Charsets.UTF_8)
                stagedFiles.add(
                    StagedProjectFile(
                        relativePath = WORKFLOW_PATH,
                        diskFile = wfFile,
                        isExecutable = false,
                        sizeBytes = wfFile.length()
                    )
                )
                injectedWorkflow = true
                workflowFileName = WORKFLOW_FILE_NAME
            }

            return StagedWorkspace(
                sessionDir = sessionDir,
                files = stagedFiles,
                detectedAppName = detectedAppName,
                injectedWorkflow = injectedWorkflow,
                workflowFileName = workflowFileName,
                totalBytes = stagedFiles.sumOf { it.sizeBytes }
            )
        } catch (e: Exception) {
            sessionDir.deleteRecursively()
            throw e
        }
    }

    /**
     * Copies any content URI directly to a disk file using a 32 KB streaming buffer.
     * Supports arbitrarily large files (multi-GB) without loading into RAM.
     */
    fun copyUriToDiskFile(
        context: Context,
        uri: Uri,
        destFile: File,
        onProgress: (bytesCopied: Long) -> Unit = {}
    ): Long {
        destFile.parentFile?.mkdirs()
        val inputStream = context.contentResolver.openInputStream(uri)
            ?: error("Tanlangan faylni o'qib bo'lmadi")

        var copied = 0L
        var lastReport = 0L
        val buffer = ByteArray(STREAM_BUFFER_SIZE)
        inputStream.use { input ->
            FileOutputStream(destFile).use { output ->
                while (true) {
                    val read = input.read(buffer)
                    if (read == -1) break
                    output.write(buffer, 0, read)
                    copied += read
                    val now = System.currentTimeMillis()
                    if (now - lastReport >= 350L) {
                        lastReport = now
                        onProgress(copied)
                    }
                }
            }
        }
        onProgress(copied)
        return copied
    }

    /**
     * Extracts an .apk from a GitHub Actions artifact ZIP, automatically unpacking
     * nested ZIP archives (ZIP-inside-ZIP) up to depth 3 if present.
     */
    fun extractApkFromArtifactZip(
        artifactZipFile: File,
        apkOutputDir: File,
        repoName: String
    ): ExtractedApkResult {
        apkOutputDir.mkdirs()
        val tempExtractDir = File(artifactZipFile.parentFile ?: apkOutputDir, "unpack_${UUID.randomUUID()}").apply {
            mkdirs()
        }
        return try {
            val foundApk = findApkRecursive(artifactZipFile, tempExtractDir, depth = 0)
                ?: error("Yuklab olingan ZIP arxiv ichida .apk fayli topilmadi")

            val safeRepo = repoName.replace(Regex("[^a-zA-Z0-9_-]"), "_").ifBlank { "app" }
            val timestamp = System.currentTimeMillis()
            val targetFileName = "${safeRepo}_${timestamp}.apk"
            val destFile = File(apkOutputDir, targetFileName)

            val canonicalBase = apkOutputDir.canonicalPath + File.separator
            if (!destFile.canonicalPath.startsWith(canonicalBase)) {
                error("Xavfli APK chiqish yo'li aniqlandi")
            }

            FileInputStream(foundApk).use { input ->
                FileOutputStream(destFile).use { output ->
                    input.copyTo(output, STREAM_BUFFER_SIZE)
                }
            }

            ExtractedApkResult(
                file = destFile,
                fileName = targetFileName,
                sizeBytes = destFile.length()
            )
        } finally {
            tempExtractDir.deleteRecursively()
        }
    }

    private fun findApkRecursive(zipFile: File, workDir: File, depth: Int): File? {
        if (depth > MAX_NESTED_ZIP_DEPTH) return null
        val nestedDir = File(workDir, "d$depth").apply { mkdirs() }
        val canonicalBase = nestedDir.canonicalPath + File.separator
        val nestedZips = mutableListOf<File>()
        val foundApks = mutableListOf<File>()
        val buffer = ByteArray(STREAM_BUFFER_SIZE)

        ZipInputStream(zipFile.inputStream().buffered(STREAM_BUFFER_SIZE)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (!entry.isDirectory) {
                    val sanitized = sanitizeRelativePath(entry.name)
                    if (sanitized != null) {
                        val lower = sanitized.lowercase()
                        val fileName = sanitized.substringAfterLast('/')
                        when {
                            lower.endsWith(".apk") -> {
                                val outFile = File(nestedDir, "${UUID.randomUUID()}_$fileName")
                                if (!outFile.canonicalPath.startsWith(canonicalBase)) {
                                    error("Xavfli ZIP yo'li aniqlandi")
                                }
                                FileOutputStream(outFile).use { out ->
                                    while (true) {
                                        val read = zis.read(buffer)
                                        if (read == -1) break
                                        out.write(buffer, 0, read)
                                    }
                                }
                                foundApks.add(outFile)
                            }
                            lower.endsWith(".zip") && depth < MAX_NESTED_ZIP_DEPTH -> {
                                val outZip = File(nestedDir, "${UUID.randomUUID()}_$fileName")
                                if (!outZip.canonicalPath.startsWith(canonicalBase)) {
                                    error("Xavfli ZIP yo'li aniqlandi")
                                }
                                FileOutputStream(outZip).use { out ->
                                    while (true) {
                                        val read = zis.read(buffer)
                                        if (read == -1) break
                                        out.write(buffer, 0, read)
                                    }
                                }
                                nestedZips.add(outZip)
                            }
                        }
                    }
                }
                zis.closeEntry()
            }
        }

        if (foundApks.isNotEmpty()) {
            // Prefer debug/release APK over test APK if multiple exist
            return foundApks.firstOrNull {
                !it.name.contains("androidTest", ignoreCase = true)
            } ?: foundApks.first()
        }

        for (innerZip in nestedZips) {
            val found = findApkRecursive(innerZip, nestedDir, depth + 1)
            if (found != null) return found
        }

        return null
    }

    private fun shouldKeepEntry(
        path: String,
        ignoredPrefixes: List<String>,
        ignoredExactFiles: Set<String>
    ): Boolean {
        val fileName = path.substringAfterLast('/')
        if (ignoredExactFiles.contains(fileName)) return false
        return ignoredPrefixes.none { prefix ->
            path.startsWith(prefix) || path.contains("/$prefix")
        }
    }

    private fun detectCommonRootPrefix(paths: List<String>): String? {
        if (paths.isEmpty()) return null
        if (!paths.all { it.contains('/') }) return null
        val firstSegments = paths.map { it.substringBefore('/') }.distinct()
        return if (firstSegments.size == 1) "${firstSegments.first()}/" else null
    }

    private fun sanitizeRelativePath(rawName: String): String? {
        val normalized = rawName.replace('\\', '/').trim('/')
        if (normalized.isEmpty()) return null
        val segments = normalized.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) {
            return null
        }
        return segments.joinToString("/")
    }

    private fun parseRootProjectName(content: String): String? {
        val regex = Regex("""rootProject\.name\s*=\s*["']([^"']+)["']""")
        return regex.find(content)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
    }

    private fun parseAppNameFromStrings(content: String): String? {
        val regex = Regex("""<string\s+name="app_name"[^>]*>([^<]+)</string>""")
        return regex.find(content)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }
    }

    private fun sanitizeArtifactName(name: String): String {
        val cleaned = name.replace(Regex("[^a-zA-Z0-9_-]"), "-").trim('-')
        return if (cleaned.isBlank()) "app-debug-apk" else "$cleaned-apk"
    }

    private fun buildAndroidWorkflowYaml(artifactName: String, branch: String): String {
        val branches = listOf(branch, "main", "master").distinct().joinToString(", ") { "\"$it\"" }
        return """
            name: Build Android APK

            on:
              workflow_dispatch:
              push:
                branches: [ $branches ]

            permissions:
              contents: read

            jobs:
              build:
                runs-on: ubuntu-latest
                steps:
                  - name: Checkout repository
                    uses: actions/checkout@v4

                  - name: Set up JDK 21
                    uses: actions/setup-java@v4
                    with:
                      java-version: '21'
                      distribution: 'temurin'

                  - name: Setup Android SDK
                    uses: android-actions/setup-android@v3

                  - name: Setup Gradle
                    uses: gradle/actions/setup-gradle@v4

                  - name: Build Debug APK
                    run: |
                      if [ -f "./gradlew" ]; then
                        chmod +x ./gradlew
                        ./gradlew assembleDebug --no-daemon
                      else
                        WRAPPER_VER=${'$'}(grep -oE 'gradle-[0-9]+(\.[0-9]+)+' gradle/wrapper/gradle-wrapper.properties 2>/dev/null | head -n1 | sed 's/gradle-//' || true)
                        if [ -n "${'$'}WRAPPER_VER" ]; then
                          gradle wrapper --gradle-version "${'$'}WRAPPER_VER" || true
                        fi
                        if [ -f "./gradlew" ]; then
                          chmod +x ./gradlew
                          ./gradlew assembleDebug --no-daemon
                        else
                          gradle assembleDebug --no-daemon
                        fi
                      fi

                  - name: Upload APK Artifact
                    uses: actions/upload-artifact@v4
                    with:
                      name: $artifactName
                      path: "**/build/outputs/apk/debug/*.apk"
                      if-no-files-found: error
        """.trimIndent() + "\n"
    }
}
