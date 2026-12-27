package com.example.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.rounded.Android
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.FolderZip
import androidx.compose.material.icons.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.RocketLaunch
import androidx.compose.material.icons.rounded.Source
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.engine.BuildPipelineManager
import com.example.engine.BuildPipelineState
import com.example.engine.UploadMode
import com.example.ui.BuildFormState
import com.example.ui.components.AnimatedBuildStatusCard
import com.example.ui.components.TerminalConsoleCard
import com.example.ui.theme.CyanContainer
import com.example.ui.theme.CyanSecondary
import com.example.ui.theme.EmeraldContainer
import com.example.ui.theme.EmeraldPrimary
import com.example.ui.theme.ErrorCoral
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.ObsidianBg
import com.example.ui.theme.OutlineDark
import com.example.ui.theme.SlateSurface
import com.example.ui.theme.SlateSurfaceVariant
import com.example.ui.theme.TextSecondaryDark

@Composable
fun BuildApkScreen(
    formState: BuildFormState,
    pipelineState: BuildPipelineState,
    onModeChanged: (UploadMode) -> Unit,
    onUsernameChanged: (String) -> Unit,
    onTokenChanged: (String) -> Unit,
    onRepoNameChanged: (String) -> Unit,
    onPrivateRepoChanged: (Boolean) -> Unit,
    onUnpackZipChanged: (Boolean) -> Unit,
    onZipSelected: (Uri) -> Unit,
    onGeneralFilesSelected: (List<Uri>) -> Unit,
    onRemoveGeneralFile: (Uri) -> Unit,
    onClearGeneralFiles: () -> Unit,
    onStartPrimaryAction: () -> Unit,
    onCancelBuild: () -> Unit,
    onClearLogs: () -> Unit,
    onLogsCopied: () -> Unit,
    onDownloadReadyApk: () -> Unit,
    onNavigateToMyApks: () -> Unit,
    onOpenRepoUrl: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    var showToken by rememberSaveable { mutableStateOf(false) }
    val scrollState = rememberScrollState()

    val zipPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
        onResult = { uri ->
            if (uri != null) {
                onZipSelected(uri)
            }
        }
    )

    val multiFilePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
        onResult = { uris ->
            if (uris.isNotEmpty()) {
                onGeneralFilesSelected(uris)
            }
        }
    )

    val isMobileMode = formState.mode == UploadMode.MOBILE_APP_APK

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 720.dp)
                .fillMaxWidth()
                .verticalScroll(scrollState)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Hero Banner Card
            ForgeHeroBanner(mode = formState.mode)

            // Two-Mode Selector: Mobil ilova (APK) | Fayl yuklash (Cheksiz GB)
            ModeSelectorBar(
                selectedMode = formState.mode,
                enabled = !pipelineState.isRunning,
                onModeSelected = onModeChanged
            )

            // Credentials + Repo + File Picker Form Card
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, OutlineDark, RoundedCornerShape(22.dp)),
                shape = RoundedCornerShape(22.dp),
                color = SlateSurface,
                tonalElevation = 3.dp
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    val fieldColors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = EmeraldPrimary,
                        unfocusedBorderColor = OutlineDark,
                        focusedLabelColor = EmeraldPrimary,
                        cursorColor = EmeraldPrimary,
                        focusedContainerColor = SlateSurfaceVariant.copy(alpha = 0.55f),
                        unfocusedContainerColor = SlateSurfaceVariant.copy(alpha = 0.35f)
                    )

                    // 1. GitHub Username (topmost)
                    OutlinedTextField(
                        value = formState.username,
                        onValueChange = onUsernameChanged,
                        enabled = !pipelineState.isRunning,
                        label = { Text(stringResource(R.string.github_username_label)) },
                        placeholder = { Text(stringResource(R.string.github_username_placeholder)) },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Rounded.Person,
                                contentDescription = null,
                                tint = CyanSecondary
                            )
                        },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Ascii,
                            imeAction = ImeAction.Next
                        ),
                        shape = RoundedCornerShape(14.dp),
                        colors = fieldColors,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("github_username_input")
                    )

                    // 2. GitHub Token / Password (below username)
                    OutlinedTextField(
                        value = formState.token,
                        onValueChange = onTokenChanged,
                        enabled = !pipelineState.isRunning,
                        label = { Text(stringResource(R.string.github_token_label)) },
                        placeholder = { Text(stringResource(R.string.github_token_placeholder)) },
                        supportingText = {
                            Text(
                                text = stringResource(R.string.github_token_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSecondaryDark
                            )
                        },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Rounded.Key,
                                contentDescription = null,
                                tint = EmeraldPrimary
                            )
                        },
                        trailingIcon = {
                            IconButton(onClick = { showToken = !showToken }) {
                                Icon(
                                    imageVector = if (showToken) {
                                        Icons.Rounded.VisibilityOff
                                    } else {
                                        Icons.Rounded.Visibility
                                    },
                                    contentDescription = stringResource(R.string.cd_toggle_password),
                                    tint = TextSecondaryDark
                                )
                            }
                        },
                        visualTransformation = if (showToken) {
                            VisualTransformation.None
                        } else {
                            PasswordVisualTransformation()
                        },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Password,
                            imeAction = ImeAction.Next
                        ),
                        shape = RoundedCornerShape(14.dp),
                        colors = fieldColors,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("github_token_input")
                    )

                    // 3. Repository Name (below token)
                    OutlinedTextField(
                        value = formState.repoName,
                        onValueChange = onRepoNameChanged,
                        enabled = !pipelineState.isRunning,
                        label = { Text(stringResource(R.string.repo_name_label)) },
                        placeholder = { Text(stringResource(R.string.repo_name_placeholder)) },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Rounded.Source,
                                contentDescription = null,
                                tint = CyanSecondary
                            )
                        },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Ascii,
                            imeAction = ImeAction.Done
                        ),
                        shape = RoundedCornerShape(14.dp),
                        colors = fieldColors,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("repo_name_input")
                    )

                    // Repository Visibility Chips
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        FilterChip(
                            selected = formState.isPrivateRepo,
                            onClick = { if (!pipelineState.isRunning) onPrivateRepoChanged(true) },
                            label = { Text("Yopiq (Private)") },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Outlined.Lock,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                            },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = EmeraldContainer,
                                selectedLabelColor = EmeraldPrimary,
                                selectedLeadingIconColor = EmeraldPrimary
                            ),
                            modifier = Modifier.testTag("repo_private_chip")
                        )
                        FilterChip(
                            selected = !formState.isPrivateRepo,
                            onClick = { if (!pipelineState.isRunning) onPrivateRepoChanged(false) },
                            label = { Text("Ochiq (Public)") },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Outlined.Public,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                            },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = CyanContainer,
                                selectedLabelColor = CyanSecondary,
                                selectedLeadingIconColor = CyanSecondary
                            ),
                            modifier = Modifier.testTag("repo_public_chip")
                        )
                    }

                    // 4. Mode-specific File Picker
                    if (isMobileMode) {
                        val zipFile = formState.selectedZipFile
                        val hasZip = zipFile != null
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .border(
                                    width = 1.5.dp,
                                    color = if (hasZip) EmeraldPrimary.copy(alpha = 0.7f) else CyanSecondary.copy(alpha = 0.45f),
                                    shape = RoundedCornerShape(16.dp)
                                )
                                .clickable(enabled = !pipelineState.isRunning) {
                                    zipPickerLauncher.launch(
                                        arrayOf(
                                            "application/zip",
                                            "application/x-zip-compressed",
                                            "application/octet-stream",
                                            "*/*"
                                        )
                                    )
                                }
                                .testTag("pick_zip_button"),
                            color = if (hasZip) {
                                EmeraldContainer.copy(alpha = 0.3f)
                            } else {
                                SlateSurfaceVariant.copy(alpha = 0.55f)
                            },
                            shape = RoundedCornerShape(16.dp)
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(44.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(
                                            if (hasZip) EmeraldPrimary.copy(alpha = 0.16f)
                                            else CyanSecondary.copy(alpha = 0.14f)
                                        ),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.FolderZip,
                                        contentDescription = null,
                                        tint = if (hasZip) EmeraldPrimary else CyanSecondary,
                                        modifier = Modifier.size(24.dp)
                                    )
                                }

                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = zipFile?.displayName ?: stringResource(R.string.pick_zip_button),
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = if (zipFile != null) {
                                            val sizeStr = if (zipFile.sizeBytes > 0) {
                                                BuildPipelineManager.formatBytes(zipFile.sizeBytes)
                                            } else {
                                                "ZIP tayyor"
                                            }
                                            "$sizeStr • Hajm cheklovisiz"
                                        } else {
                                            "Android loyiha .zip (cheklovsiz hajm)"
                                        },
                                        style = MaterialTheme.typography.bodySmall.copy(
                                            fontFamily = if (hasZip) JetBrainsMonoFontFamily else MaterialTheme.typography.bodySmall.fontFamily
                                        ),
                                        color = if (hasZip) EmeraldPrimary else TextSecondaryDark
                                    )
                                }

                                Icon(
                                    imageVector = Icons.Rounded.CloudUpload,
                                    contentDescription = null,
                                    tint = if (hasZip) EmeraldPrimary else CyanSecondary
                                )
                            }
                        }
                    } else {
                        // General Files Mode (unlimited size & unlimited file count)
                        val selectedFiles = formState.selectedGeneralFiles
                        val hasFiles = selectedFiles.isNotEmpty()
                        val totalBytes = selectedFiles.sumOf { it.sizeBytes }
                        val hasAnyZip = selectedFiles.any { it.displayName.endsWith(".zip", ignoreCase = true) }

                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .border(
                                    width = 1.5.dp,
                                    color = if (hasFiles) EmeraldPrimary.copy(alpha = 0.7f) else CyanSecondary.copy(alpha = 0.45f),
                                    shape = RoundedCornerShape(16.dp)
                                )
                                .clickable(enabled = !pipelineState.isRunning) {
                                    multiFilePickerLauncher.launch(arrayOf("*/*"))
                                }
                                .testTag("pick_any_files_button"),
                            color = if (hasFiles) {
                                EmeraldContainer.copy(alpha = 0.3f)
                            } else {
                                SlateSurfaceVariant.copy(alpha = 0.55f)
                            },
                            shape = RoundedCornerShape(16.dp)
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(44.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(
                                            if (hasFiles) EmeraldPrimary.copy(alpha = 0.16f)
                                            else CyanSecondary.copy(alpha = 0.14f)
                                        ),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.UploadFile,
                                        contentDescription = null,
                                        tint = if (hasFiles) EmeraldPrimary else CyanSecondary,
                                        modifier = Modifier.size(24.dp)
                                    )
                                }

                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = if (hasFiles) {
                                            "${selectedFiles.size} ta fayl tanlandi"
                                        } else {
                                            "Istalgan fayl(lar)ni tanlash"
                                        },
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    Text(
                                        text = if (hasFiles) {
                                            "${BuildPipelineManager.formatBytes(totalBytes)} • Cheksiz GB qo'llab-quvvatlanadi"
                                        } else {
                                            "ZIP, video, dastur, hujjat — cheksiz GB"
                                        },
                                        style = MaterialTheme.typography.bodySmall.copy(
                                            fontFamily = if (hasFiles) JetBrainsMonoFontFamily else MaterialTheme.typography.bodySmall.fontFamily
                                        ),
                                        color = if (hasFiles) EmeraldPrimary else TextSecondaryDark
                                    )
                                }

                                Icon(
                                    imageVector = Icons.Rounded.CloudUpload,
                                    contentDescription = null,
                                    tint = if (hasFiles) EmeraldPrimary else CyanSecondary
                                )
                            }
                        }

                        // Selected files preview list
                        if (hasFiles) {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                if (!pipelineState.isRunning && selectedFiles.size > 1) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.End
                                    ) {
                                        androidx.compose.material3.TextButton(
                                            onClick = onClearGeneralFiles
                                        ) {
                                            Text(
                                                text = "Hammasini tozalash",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = ErrorCoral
                                            )
                                        }
                                    }
                                }
                                selectedFiles.take(6).forEach { file ->
                                    Surface(
                                        color = SlateSurfaceVariant.copy(alpha = 0.65f),
                                        shape = RoundedCornerShape(10.dp),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(start = 10.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Icon(
                                                imageVector = if (file.displayName.endsWith(".zip", ignoreCase = true)) {
                                                    Icons.Rounded.FolderZip
                                                } else {
                                                    Icons.Rounded.InsertDriveFile
                                                },
                                                contentDescription = null,
                                                tint = CyanSecondary,
                                                modifier = Modifier.size(18.dp)
                                            )
                                            Spacer(modifier = Modifier.width(8.dp))
                                            Text(
                                                text = file.displayName,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f)
                                            )
                                            Text(
                                                text = BuildPipelineManager.formatBytes(file.sizeBytes),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = TextSecondaryDark,
                                                modifier = Modifier.padding(horizontal = 6.dp)
                                            )
                                            if (!pipelineState.isRunning) {
                                                IconButton(
                                                    onClick = { onRemoveGeneralFile(file.uri) }
                                                ) {
                                                    Icon(
                                                        imageVector = Icons.Rounded.Close,
                                                        contentDescription = "Olib tashlash",
                                                        tint = TextSecondaryDark,
                                                        modifier = Modifier.size(16.dp)
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                                if (selectedFiles.size > 6) {
                                    Text(
                                        text = "...va yana ${selectedFiles.size - 6} ta fayl",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = TextSecondaryDark,
                                        modifier = Modifier.padding(horizontal = 4.dp)
                                    )
                                }
                            }
                        }

                        // Toggle: unpack ZIP contents in General Files mode
                        AnimatedVisibility(visible = hasAnyZip) {
                            Surface(
                                color = SlateSurfaceVariant.copy(alpha = 0.5f),
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .border(1.dp, OutlineDark, RoundedCornerShape(14.dp))
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 14.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = "ZIP ichidagilarni ochib yuklash",
                                            style = MaterialTheme.typography.labelLarge,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                        Text(
                                            text = "O'chirilsa ZIP faylning o'zi bitta fayl bo'lib yuklanadi",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = TextSecondaryDark
                                        )
                                    }
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Switch(
                                        checked = formState.unpackZipInGeneralMode,
                                        onCheckedChange = onUnpackZipChanged,
                                        enabled = !pipelineState.isRunning,
                                        colors = SwitchDefaults.colors(
                                            checkedThumbColor = ObsidianBg,
                                            checkedTrackColor = EmeraldPrimary
                                        ),
                                        modifier = Modifier.testTag("unpack_zip_toggle")
                                    )
                                }
                            }
                        }
                    }

                    // Validation Error Banner
                    AnimatedVisibility(visible = formState.validationError != null) {
                        Surface(
                            color = ErrorCoral.copy(alpha = 0.14f),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .border(1.dp, ErrorCoral.copy(alpha = 0.4f), RoundedCornerShape(12.dp))
                        ) {
                            Text(
                                text = formState.validationError.orEmpty(),
                                style = MaterialTheme.typography.bodyMedium,
                                color = ErrorCoral,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
                            )
                        }
                    }

                    // 5. Primary Action Button
                    if (pipelineState.isRunning) {
                        OutlinedButton(
                            onClick = onCancelBuild,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(54.dp)
                                .testTag("cancel_build_button"),
                            shape = RoundedCornerShape(16.dp),
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = ErrorCoral
                            )
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = null,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.cancel_build_button),
                                style = MaterialTheme.typography.labelLarge
                            )
                        }
                    } else {
                        Button(
                            onClick = onStartPrimaryAction,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(54.dp)
                                .testTag("start_build_button"),
                            shape = RoundedCornerShape(16.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = EmeraldPrimary,
                                contentColor = Color(0xFF00291B)
                            )
                        ) {
                            Icon(
                                imageVector = if (isMobileMode) {
                                    Icons.Rounded.RocketLaunch
                                } else {
                                    Icons.Rounded.CloudUpload
                                },
                                contentDescription = null,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Text(
                                text = if (isMobileMode) {
                                    "Yuklash va APK yaratish"
                                } else {
                                    "GitHub'ga yuklash"
                                },
                                style = MaterialTheme.typography.titleSmall.copy(
                                    fontWeight = FontWeight.Bold
                                )
                            )
                        }
                    }
                }
            }

            // 6. Animated Status Card (with "APK tayyor, yuklab oling!" CTA)
            AnimatedBuildStatusCard(
                state = pipelineState,
                onDownloadReadyApk = onDownloadReadyApk,
                onNavigateToMyApks = onNavigateToMyApks,
                onOpenRepoUrl = onOpenRepoUrl
            )

            // 7. Real-Time Terminal Console
            TerminalConsoleCard(
                logs = pipelineState.logs,
                isRunning = pipelineState.isRunning,
                onClearLogs = onClearLogs,
                onLogsCopied = onLogsCopied
            )

            Spacer(modifier = Modifier.height(12.dp))
        }
    }
}

@Composable
private fun ModeSelectorBar(
    selectedMode: UploadMode,
    enabled: Boolean,
    onModeSelected: (UploadMode) -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, OutlineDark, RoundedCornerShape(18.dp)),
        shape = RoundedCornerShape(18.dp),
        color = SlateSurface
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            ModeOptionButton(
                title = "Mobil ilova",
                subtitle = "ZIP → APK yasash",
                icon = Icons.Rounded.Android,
                selected = selectedMode == UploadMode.MOBILE_APP_APK,
                enabled = enabled,
                onClick = { onModeSelected(UploadMode.MOBILE_APP_APK) },
                modifier = Modifier
                    .weight(1f)
                    .testTag("mode_mobile_app")
            )
            ModeOptionButton(
                title = "Fayl yuklash",
                subtitle = "Cheksiz GB oddiy",
                icon = Icons.Rounded.CloudUpload,
                selected = selectedMode == UploadMode.GENERAL_FILES,
                enabled = enabled,
                onClick = { onModeSelected(UploadMode.GENERAL_FILES) },
                modifier = Modifier
                    .weight(1f)
                    .testTag("mode_general_files")
            )
        }
    }
}

@Composable
private fun ModeOptionButton(
    title: String,
    subtitle: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .then(
                if (selected) {
                    Modifier.border(
                        1.dp,
                        EmeraldPrimary.copy(alpha = 0.55f),
                        RoundedCornerShape(14.dp)
                    )
                } else {
                    Modifier
                }
            )
            .clickable(enabled = enabled, onClick = onClick),
        color = if (selected) EmeraldContainer.copy(alpha = 0.72f) else Color.Transparent,
        shape = RoundedCornerShape(14.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (selected) EmeraldPrimary else TextSecondaryDark,
                modifier = Modifier.size(20.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Column {
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelLarge.copy(
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                    ),
                    color = if (selected) EmeraldPrimary else MaterialTheme.colorScheme.onSurface,
                    maxLines = 1
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (selected) EmeraldPrimary.copy(alpha = 0.85f) else TextSecondaryDark,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun ForgeHeroBanner(mode: UploadMode) {
    val isMobile = mode == UploadMode.MOBILE_APP_APK
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(128.dp)
            .clip(RoundedCornerShape(22.dp))
            .border(1.dp, OutlineDark, RoundedCornerShape(22.dp))
    ) {
        Image(
            painter = painterResource(id = R.drawable.img_forge_banner),
            contentDescription = stringResource(R.string.cd_hero_banner),
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize()
        )
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.horizontalGradient(
                        colors = listOf(
                            ObsidianBg.copy(alpha = 0.92f),
                            ObsidianBg.copy(alpha = 0.65f),
                            ObsidianBg.copy(alpha = 0.35f)
                        )
                    )
                )
        )
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(18.dp),
            verticalArrangement = Arrangement.Center
        ) {
            Surface(
                color = (if (isMobile) EmeraldPrimary else CyanSecondary).copy(alpha = 0.16f),
                shape = RoundedCornerShape(99.dp),
                modifier = Modifier.border(
                    1.dp,
                    (if (isMobile) EmeraldPrimary else CyanSecondary).copy(alpha = 0.45f),
                    RoundedCornerShape(99.dp)
                )
            ) {
                Text(
                    text = if (isMobile) {
                        "MOBIL ILOVA • GITHUB APK"
                    } else {
                        "FAYL YUKLASH • CHEKSIZ GB"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (isMobile) EmeraldPrimary else CyanSecondary,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = if (isMobile) {
                    "GitHub Cloud APK Forge"
                } else {
                    "Cheksiz fayl yuklash"
                },
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onBackground
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = if (isMobile) {
                    "ZIP faylni yuklang — GitHub APK yasaydi va avtomatik yuklab beradi"
                } else {
                    "Istalgan hajmdagi fayl yoki ZIP ni to'g'ridan-to'g'ri GitHub'ga yuklang"
                },
                style = MaterialTheme.typography.bodySmall,
                color = TextSecondaryDark,
                maxLines = 2
            )
        }
    }
}
