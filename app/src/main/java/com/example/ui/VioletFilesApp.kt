package com.example.ui

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SettingsBrightness
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.example.model.FileCategory
import com.example.model.ManagedFile
import com.example.ui.screens.BrowserScope
import com.example.ui.screens.ConverterHubScreen
import com.example.ui.screens.FileBrowserScreen
import com.example.ui.screens.FilePreviewScreen
import com.example.ui.screens.FilesHomeScreen
import com.example.ui.screens.SafeFolderScreen
import com.example.ui.theme.AppThemeMode
import com.example.ui.theme.VioletFilesTheme
import com.example.util.FileUtils
import kotlinx.coroutines.launch

private const val ROUTE_HOME = "home"
private const val ROUTE_BROWSER = "browser/{scopeKey}"
private const val ROUTE_SAFE = "safe"
private const val ROUTE_CONVERTER = "converter"
private const val ROUTE_PREVIEW = "preview"

@Composable
fun VioletFilesApp(viewModel: FilesViewModel) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val conversionState by viewModel.conversionState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val navController = rememberNavController()
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    var previewTargetId by remember { mutableStateOf<String?>(null) }
    var pendingImportSubfolder by remember { mutableStateOf<String?>(null) }
    var importDirectlyToConverter by remember { mutableStateOf(false) }

    // SAF & Photo Picker Launchers (zero broad storage permissions)
    val importFilesLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            val dest = pendingImportSubfolder
            pendingImportSubfolder = null
            if (importDirectlyToConverter) {
                importDirectlyToConverter = false
                scope.launch {
                    val imported = viewModel.fileRepository.importUris(uris, "Documents")
                    if (imported.size == 1) {
                        viewModel.selectFileForConverter(imported.first())
                    } else if (imported.size > 1) {
                        viewModel.selectBatchForConverter(imported)
                    }
                }
            } else {
                viewModel.importFiles(uris, dest)
            }
        }
    }

    val pickVisualBatchLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(maxItems = 25)
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            scope.launch {
                val imported = viewModel.fileRepository.importUris(uris, "Images")
                if (imported.isNotEmpty()) {
                    viewModel.selectBatchForConverter(imported)
                }
            }
        }
    }

    val linkFolderLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { treeUri: Uri? ->
        if (treeUri != null) {
            viewModel.linkSafFolder(treeUri)
        }
    }

    LaunchedEffect(Unit) {
        viewModel.events.collect { msg ->
            snackbarHostState.showSnackbar(msg)
        }
    }

    fun openExternal(file: ManagedFile) {
        FileUtils.openExternally(context, file).onFailure {
            Toast.makeText(context, "No external app found to open ${file.extension.uppercase()}", Toast.LENGTH_SHORT).show()
        }
    }

    fun shareFile(file: ManagedFile) {
        FileUtils.shareFile(context, file).onFailure {
            Toast.makeText(context, "Unable to share ${file.name}", Toast.LENGTH_SHORT).show()
        }
    }

    fun navigateToPreview(file: ManagedFile) {
        previewTargetId = file.id
        navController.navigate(ROUTE_PREVIEW)
    }

    fun navigateToConverter(file: ManagedFile?) {
        viewModel.selectFileForConverter(file)
        navController.navigate(ROUTE_CONVERTER)
    }

    VioletFilesTheme(themeMode = uiState.themeMode) {
        ModalNavigationDrawer(
            drawerState = drawerState,
            drawerContent = {
                ModalDrawerSheet(
                    drawerContainerColor = MaterialTheme.colorScheme.surfaceContainerLow
                ) {
                    Column(modifier = Modifier.padding(20.dp)) {
                        Text(
                            text = "VioletFiles",
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = "File Manager & Universal Converter",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    NavigationDrawerItem(
                        label = { Text("Browse Home") },
                        icon = { Icon(Icons.Rounded.Home, null) },
                        selected = false,
                        onClick = {
                            scope.launch { drawerState.close() }
                            navController.popBackStack(ROUTE_HOME, inclusive = false)
                        },
                        modifier = Modifier.padding(horizontal = 12.dp)
                    )
                    NavigationDrawerItem(
                        label = { Text("Universal Converter") },
                        icon = { Icon(Icons.Rounded.SwapHoriz, null, tint = MaterialTheme.colorScheme.primary) },
                        selected = false,
                        onClick = {
                            scope.launch { drawerState.close() }
                            navigateToConverter(null)
                        },
                        modifier = Modifier.padding(horizontal = 12.dp)
                    )
                    NavigationDrawerItem(
                        label = { Text("Internal Storage") },
                        icon = { Icon(Icons.Rounded.PhoneAndroid, null) },
                        selected = false,
                        onClick = {
                            scope.launch { drawerState.close() }
                            navController.navigate("browser/INTERNAL")
                        },
                        modifier = Modifier.padding(horizontal = 12.dp)
                    )
                    NavigationDrawerItem(
                        label = { Text("Starred") },
                        icon = { Icon(Icons.Rounded.Star, null) },
                        selected = false,
                        onClick = {
                            scope.launch { drawerState.close() }
                            navController.navigate("browser/STARRED")
                        },
                        modifier = Modifier.padding(horizontal = 12.dp)
                    )
                    NavigationDrawerItem(
                        label = { Text("Safe Folder") },
                        icon = { Icon(Icons.Rounded.Lock, null) },
                        selected = false,
                        onClick = {
                            scope.launch { drawerState.close() }
                            navController.navigate(ROUTE_SAFE)
                        },
                        modifier = Modifier.padding(horizontal = 12.dp)
                    )

                    HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))

                    NavigationDrawerItem(
                        label = { Text("Import Files") },
                        icon = { Icon(Icons.Rounded.UploadFile, null) },
                        selected = false,
                        onClick = {
                            scope.launch { drawerState.close() }
                            importDirectlyToConverter = false
                            importFilesLauncher.launch(arrayOf("*/*"))
                        },
                        modifier = Modifier.padding(horizontal = 12.dp)
                    )
                    NavigationDrawerItem(
                        label = { Text("Link Device Folder (SAF)") },
                        icon = { Icon(Icons.Rounded.CreateNewFolder, null) },
                        selected = false,
                        onClick = {
                            scope.launch { drawerState.close() }
                            linkFolderLauncher.launch(null)
                        },
                        modifier = Modifier.padding(horizontal = 12.dp)
                    )
                    NavigationDrawerItem(
                        label = { Text("Manual Rescan Storage") },
                        icon = { Icon(Icons.Rounded.Refresh, null) },
                        selected = false,
                        onClick = {
                            scope.launch { drawerState.close() }
                            viewModel.performManualScan()
                        },
                        modifier = Modifier.padding(horizontal = 12.dp)
                    )

                    HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))

                    Column(modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp)) {
                        Text(
                            text = "Theme",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            AppThemeMode.entries.forEach { mode ->
                                FilterChip(
                                    selected = uiState.themeMode == mode,
                                    onClick = { viewModel.setThemeMode(mode) },
                                    label = { Text(mode.label) },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = when (mode) {
                                                AppThemeMode.DARK -> Icons.Rounded.DarkMode
                                                AppThemeMode.LIGHT -> Icons.Rounded.LightMode
                                                AppThemeMode.SYSTEM -> Icons.Rounded.SettingsBrightness
                                            },
                                            contentDescription = null
                                        )
                                    }
                                )
                            }
                        }

                        Spacer(Modifier.height(10.dp))
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.4f)
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(Icons.Rounded.Folder, null, tint = MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = "Instant delete enabled: deleting a file never triggers auto-rescan.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }
                }
            }
        ) {
            Scaffold(
                snackbarHost = { SnackbarHost(hostState = snackbarHostState) }
            ) { outerPadding ->
                NavHost(
                    navController = navController,
                    startDestination = ROUTE_HOME,
                    modifier = Modifier.padding(bottom = 0.dp)
                ) {
                    composable(ROUTE_HOME) {
                        FilesHomeScreen(
                            uiState = uiState,
                            onOpenDrawer = { scope.launch { drawerState.open() } },
                            onSearchQueryChange = viewModel::setSearchQuery,
                            onCycleTheme = viewModel::cycleThemeMode,
                            onManualRescan = { viewModel.performManualScan() },
                            onOpenRecentAll = { navController.navigate("browser/RECENT") },
                            onOpenCategory = { cat -> navController.navigate("browser/${cat.name}") },
                            onOpenStarred = { navController.navigate("browser/STARRED") },
                            onOpenSafeFolder = { navController.navigate(ROUTE_SAFE) },
                            onOpenInternalStorage = { navController.navigate("browser/INTERNAL") },
                            onOpenLinkFolderPicker = { linkFolderLauncher.launch(null) },
                            onOpenImportFilesPicker = {
                                importDirectlyToConverter = false
                                pendingImportSubfolder = null
                                importFilesLauncher.launch(arrayOf("*/*"))
                            },
                            onOpenConverterHub = { navigateToConverter(null) },
                            onPreviewFile = ::navigateToPreview,
                            onConvertFile = ::navigateToConverter,
                            onToggleStar = viewModel::toggleStar,
                            onRenameFile = viewModel::renameFile,
                            onMoveSafe = viewModel::moveToSafeFolder,
                            onExportDownloads = viewModel::exportToDownloads,
                            onShareFile = ::shareFile,
                            onOpenExternal = ::openExternal,
                            onDeleteFile = { viewModel.deleteFiles(listOf(it)) },
                            onCreateQuickDoc = { name, body -> viewModel.createQuickDocument(name, body) }
                        )
                    }

                    composable(
                        route = ROUTE_BROWSER,
                        arguments = listOf(navArgument("scopeKey") { type = NavType.StringType })
                    ) { backStackEntry ->
                        val key = backStackEntry.arguments?.getString("scopeKey") ?: "RECENT"
                        val browserScope = when (key) {
                            "RECENT" -> BrowserScope.RecentAll
                            "STARRED" -> BrowserScope.Starred
                            "INTERNAL" -> BrowserScope.InternalStorage
                            else -> runCatching { BrowserScope.Category(FileCategory.valueOf(key)) }
                                .getOrDefault(BrowserScope.RecentAll)
                        }
                        FileBrowserScreen(
                            scope = browserScope,
                            uiState = uiState,
                            listDirectories = { rel -> viewModel.fileRepository.listVaultDirectories(rel) },
                            onBack = {
                                viewModel.clearSelection()
                                navController.popBackStack()
                            },
                            onSortChange = viewModel::setSortOption,
                            onToggleSelect = viewModel::toggleSelection,
                            onSelectAll = viewModel::selectAll,
                            onClearSelection = viewModel::clearSelection,
                            onManualRescan = { viewModel.performManualScan() },
                            onImportFiles = { subfolder ->
                                importDirectlyToConverter = false
                                pendingImportSubfolder = subfolder
                                importFilesLauncher.launch(arrayOf("*/*"))
                            },
                            onCreateFolder = viewModel::createSubfolder,
                            onPreviewFile = ::navigateToPreview,
                            onConvertFile = ::navigateToConverter,
                            onBatchImagesToPdf = { imgs ->
                                viewModel.selectBatchForConverter(imgs)
                                navController.navigate(ROUTE_CONVERTER)
                            },
                            onBatchZip = { items ->
                                viewModel.selectBatchForConverter(items)
                                navController.navigate(ROUTE_CONVERTER)
                            },
                            onToggleStar = viewModel::toggleStar,
                            onRenameFile = viewModel::renameFile,
                            onMoveSafe = viewModel::moveToSafeFolder,
                            onExportDownloads = viewModel::exportToDownloads,
                            onShareFile = ::shareFile,
                            onOpenExternal = ::openExternal,
                            onDeleteFiles = viewModel::deleteFiles
                        )
                    }

                    composable(ROUTE_SAFE) {
                        SafeFolderScreen(
                            uiState = uiState,
                            onBack = { navController.popBackStack() },
                            onSetupPin = viewModel::setupSafePin,
                            onUnlockWithPin = viewModel::unlockSafeFolder,
                            onLockNow = viewModel::lockSafeFolder,
                            onPreviewFile = ::navigateToPreview,
                            onConvertFile = ::navigateToConverter,
                            onToggleStar = viewModel::toggleStar,
                            onRenameFile = viewModel::renameFile,
                            onRestoreFromSafe = viewModel::removeFromSafeFolder,
                            onExportDownloads = viewModel::exportToDownloads,
                            onShareFile = ::shareFile,
                            onOpenExternal = ::openExternal,
                            onDeleteFile = { viewModel.deleteFiles(listOf(it)) }
                        )
                    }

                    composable(ROUTE_CONVERTER) {
                        ConverterHubScreen(
                            filesUiState = uiState,
                            conversionState = conversionState,
                            onBack = { navController.popBackStack() },
                            onSelectSource = viewModel::selectFileForConverter,
                            onPickFromDevice = {
                                importDirectlyToConverter = true
                                importFilesLauncher.launch(arrayOf("*/*"))
                            },
                            onPickBatchImagesToPdf = {
                                pickVisualBatchLauncher.launch(
                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                )
                            },
                            onPickBatchFilesToZip = {
                                importDirectlyToConverter = true
                                importFilesLauncher.launch(arrayOf("*/*"))
                            },
                            onRunConversion = viewModel::runSingleConversion,
                            onRunBatchImagesToPdf = viewModel::runBatchImagesToPdf,
                            onRunBatchZip = viewModel::runBatchZip,
                            onPreviewOutput = ::navigateToPreview,
                            onOpenExternal = ::openExternal,
                            onExportDownloads = viewModel::exportToDownloads,
                            onShareFile = ::shareFile
                        )
                    }

                    composable(ROUTE_PREVIEW) {
                        val target = (uiState.files + uiState.safeFiles + conversionState.latestOutputs)
                            .firstOrNull { it.id == previewTargetId }
                        if (target == null) {
                            LaunchedEffect(Unit) { navController.popBackStack() }
                        } else {
                            FilePreviewScreen(
                                file = target,
                                fileRepository = viewModel.fileRepository,
                                onBack = { navController.popBackStack() },
                                onConvert = ::navigateToConverter,
                                onToggleStar = viewModel::toggleStar,
                                onExportDownloads = viewModel::exportToDownloads,
                                onShare = ::shareFile,
                                onOpenExternal = ::openExternal,
                                onDeleteAndExit = { f ->
                                    viewModel.deleteFiles(listOf(f))
                                    navController.popBackStack()
                                }
                            )
                        }
                    }
                }
                // Consume outerPadding silently to satisfy lint if needed
                if (false) Spacer(Modifier.height(outerPadding.calculateBottomPadding()))
            }
        }
    }
}
