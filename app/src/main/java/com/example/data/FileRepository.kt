package com.example.data

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import com.example.data.local.CachedFileDao
import com.example.data.local.CachedFileEntity
import com.example.data.local.ConversionHistoryDao
import com.example.data.local.ConversionRecordEntity
import com.example.data.local.UserPreferencesRepository
import com.example.model.FileCategory
import com.example.model.FileOrigin
import com.example.model.LinkedFolder
import com.example.model.ManagedFile
import com.example.model.StorageStats
import com.example.util.FileUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.util.UUID

class FileRepository(
    private val context: Context,
    private val cachedFileDao: CachedFileDao,
    private val conversionHistoryDao: ConversionHistoryDao,
    private val prefsRepository: UserPreferencesRepository
) {

    val vaultRoot: File by lazy {
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        File(base, "VioletVault").apply {
            if (!exists()) mkdirs()
            listOf("Downloads", "Documents", "Converted", "Images", "Audio", "Videos", "Archives").forEach { sub ->
                File(this, sub).apply { if (!exists()) mkdirs() }
            }
        }
    }

    val convertedDir: File by lazy {
        File(vaultRoot, "Converted").apply { if (!exists()) mkdirs() }
    }

    val safeVaultDir: File by lazy {
        File(context.filesDir, "safe_vault").apply { if (!exists()) mkdirs() }
    }

    val allFilesFlow: Flow<List<ManagedFile>> = cachedFileDao.observeAllFiles().map { list ->
        list.map { it.toDomain() }
    }

    val recentConversionsFlow: Flow<List<ConversionRecordEntity>> = conversionHistoryDao.observeRecentConversions()

    fun getStorageStats(indexedBytes: Long): StorageStats {
        val statFs = StatFs(vaultRoot.absolutePath)
        val total = statFs.totalBytes
        val free = statFs.availableBytes
        return StorageStats(
            totalBytes = total,
            freeBytes = free,
            indexedBytes = indexedBytes
        )
    }

    fun getLinkedFolders(): List<LinkedFolder> {
        return context.contentResolver.persistedUriPermissions
            .filter { it.isReadPermission }
            .map { perm ->
                val docId = runCatching { DocumentsContract.getTreeDocumentId(perm.uri) }.getOrNull() ?: "Linked Folder"
                val cleanName = docId.substringAfterLast(':').ifBlank { "Internal Storage" }
                LinkedFolder(uriString = perm.uri.toString(), displayName = cleanName)
            }
    }

    /**
     * Explicit storage scan. Only invoked on first initialization or when user manually triggers "Rescan".
     * Deleting a single file NEVER invokes this method.
     */
    suspend fun performManualScan(): Int = withContext(Dispatchers.IO) {
        val previousSnapshot = cachedFileDao.getAllSnapshot().associateBy { it.id }
        val starredIds = previousSnapshot.filterValues { it.isStarred }.keys

        val discovered = mutableListOf<CachedFileEntity>()

        // 1. Scan VioletVault managed local workspace
        scanDirectoryRecursively(
            dir = vaultRoot,
            root = vaultRoot,
            origin = FileOrigin.APP_VAULT,
            isSafe = false,
            starredIds = starredIds,
            out = discovered
        )

        // 2. Scan private Safe Folder
        scanDirectoryRecursively(
            dir = safeVaultDir,
            root = safeVaultDir,
            origin = FileOrigin.SAFE_FOLDER,
            isSafe = true,
            starredIds = starredIds,
            out = discovered
        )

        // 3. Scan persisted SAF linked trees (if user granted any device folder via OpenDocumentTree)
        val linkedTrees = prefsRepository.linkedTrees.first()
        for (treeStr in linkedTrees) {
            val treeUri = Uri.parse(treeStr)
            scanSafTree(treeUri, starredIds, discovered)
        }

        // 4. Scan app-accessible MediaStore Downloads / Documents (API 29+ scoped storage, no broad perms)
        scanAccessibleMediaStore(starredIds, discovered)

        val uniqueById = discovered.distinctBy { it.id }
        cachedFileDao.clearNonSafeFiles()
        // Re-upsert all discovered files (preserving safe folder entries)
        cachedFileDao.upsertAll(uniqueById)
        prefsRepository.markScanCompleted(System.currentTimeMillis())
        uniqueById.size
    }

    /**
     * Surgical delete: removes file(s) from disk/SAF/MediaStore and deletes ONLY their rows from Room.
     * ZERO full-storage rescan!
     */
    suspend fun deleteFilesWithoutRescan(files: List<ManagedFile>): Int = withContext(Dispatchers.IO) {
        if (files.isEmpty()) return@withContext 0
        val deletedIds = mutableListOf<String>()

        for (file in files) {
            val removed = deletePhysicalFile(file)
            if (removed) {
                deletedIds.add(file.id)
            }
        }

        if (deletedIds.isNotEmpty()) {
            cachedFileDao.deleteByIds(deletedIds)
        }
        deletedIds.size
    }

    private fun deletePhysicalFile(file: ManagedFile): Boolean {
        return try {
            if (file.uriString.startsWith("content://")) {
                val uri = Uri.parse(file.uriString)
                when (file.origin) {
                    FileOrigin.SAF_TREE -> DocumentsContract.deleteDocument(context.contentResolver, uri)
                    FileOrigin.MEDIA_STORE -> context.contentResolver.delete(uri, null, null) > 0
                    else -> context.contentResolver.delete(uri, null, null) > 0
                }
            } else {
                val target = File(file.uriString.removePrefix("file://"))
                !target.exists() || target.delete()
            }
        } catch (_: Exception) {
            false
        }
    }

    suspend fun toggleStarred(file: ManagedFile) = withContext(Dispatchers.IO) {
        cachedFileDao.setStarred(file.id, !file.isStarred)
    }

    suspend fun moveToSafeFolder(file: ManagedFile): Result<ManagedFile> = withContext(Dispatchers.IO) {
        runCatching {
            val destFile = uniqueTargetFile(safeVaultDir, file.name)
            openInputStream(file)?.use { input ->
                destFile.outputStream().use { output -> input.copyTo(output) }
            } ?: error("Cannot read source file")

            deletePhysicalFile(file)
            cachedFileDao.deleteById(file.id)

            val newEntity = CachedFileEntity(
                id = destFile.absolutePath,
                name = destFile.name,
                extension = FileUtils.getExtension(destFile.name),
                mimeType = file.mimeType,
                sizeBytes = destFile.length(),
                lastModified = destFile.lastModified(),
                uriString = Uri.fromFile(destFile).toString(),
                parentFolder = "Safe folder",
                relativePath = "Safe folder/${destFile.name}",
                categoryName = file.category.name,
                originName = FileOrigin.SAFE_FOLDER.name,
                isStarred = file.isStarred,
                isInSafeFolder = true,
                sourceTag = "Safe Folder"
            )
            cachedFileDao.upsert(newEntity)
            newEntity.toDomain()
        }
    }

    suspend fun removeFromSafeFolder(file: ManagedFile): Result<ManagedFile> = withContext(Dispatchers.IO) {
        runCatching {
            val targetSubfolder = when (file.category) {
                FileCategory.IMAGES -> "Images"
                FileCategory.VIDEOS -> "Videos"
                FileCategory.AUDIO -> "Audio"
                FileCategory.DOWNLOADS -> "Downloads"
                FileCategory.ARCHIVES -> "Converted"
                FileCategory.DOCUMENTS -> "Documents"
            }
            val destDir = File(vaultRoot, targetSubfolder).apply { mkdirs() }
            val destFile = uniqueTargetFile(destDir, file.name)

            openInputStream(file)?.use { input ->
                destFile.outputStream().use { output -> input.copyTo(output) }
            } ?: error("Cannot read safe file")

            deletePhysicalFile(file)
            cachedFileDao.deleteById(file.id)

            val newEntity = CachedFileEntity(
                id = destFile.absolutePath,
                name = destFile.name,
                extension = FileUtils.getExtension(destFile.name),
                mimeType = file.mimeType,
                sizeBytes = destFile.length(),
                lastModified = destFile.lastModified(),
                uriString = Uri.fromFile(destFile).toString(),
                parentFolder = targetSubfolder,
                relativePath = "$targetSubfolder/${destFile.name}",
                categoryName = file.category.name,
                originName = FileOrigin.APP_VAULT.name,
                isStarred = file.isStarred,
                isInSafeFolder = false,
                sourceTag = targetSubfolder
            )
            cachedFileDao.upsert(newEntity)
            newEntity.toDomain()
        }
    }

    suspend fun renameFile(file: ManagedFile, newNameRaw: String): Result<ManagedFile> = withContext(Dispatchers.IO) {
        runCatching {
            val sanitized = newNameRaw.trim().replace("/", "_")
            require(sanitized.isNotBlank()) { "Filename cannot be empty" }
            val finalName = if (FileUtils.getExtension(sanitized).isEmpty() && file.extension.isNotEmpty()) {
                "$sanitized.${file.extension}"
            } else {
                sanitized
            }

            if (file.uriString.startsWith("content://")) {
                val uri = Uri.parse(file.uriString)
                val renamedUri = DocumentsContract.renameDocument(context.contentResolver, uri, finalName)
                    ?: error("Rename not supported for this document provider")
                cachedFileDao.deleteById(file.id)
                val ext = FileUtils.getExtension(finalName)
                val updated = CachedFileEntity(
                    id = renamedUri.toString(),
                    name = finalName,
                    extension = ext,
                    mimeType = FileUtils.inferMimeType(finalName, file.mimeType),
                    sizeBytes = file.sizeBytes,
                    lastModified = System.currentTimeMillis(),
                    uriString = renamedUri.toString(),
                    parentFolder = file.parentFolder,
                    relativePath = file.relativePath.substringBeforeLast('/', "") + "/$finalName",
                    categoryName = FileUtils.classifyCategory(ext, file.mimeType, file.parentFolder).name,
                    originName = file.origin.name,
                    isStarred = file.isStarred,
                    isInSafeFolder = file.isInSafeFolder,
                    sourceTag = file.sourceTag
                )
                cachedFileDao.upsert(updated)
                updated.toDomain()
            } else {
                val oldFile = File(file.uriString.removePrefix("file://"))
                val target = File(oldFile.parentFile, finalName)
                require(!target.exists()) { "A file named '$finalName' already exists" }
                require(oldFile.renameTo(target)) { "Failed to rename file" }
                cachedFileDao.deleteById(file.id)
                val ext = FileUtils.getExtension(finalName)
                val mime = FileUtils.inferMimeType(finalName, file.mimeType)
                val rel = if (file.isInSafeFolder) {
                    "Safe folder/$finalName"
                } else {
                    target.relativeTo(vaultRoot).path
                }
                val updated = CachedFileEntity(
                    id = target.absolutePath,
                    name = finalName,
                    extension = ext,
                    mimeType = mime,
                    sizeBytes = target.length(),
                    lastModified = target.lastModified(),
                    uriString = Uri.fromFile(target).toString(),
                    parentFolder = target.parentFile?.name ?: file.parentFolder,
                    relativePath = rel,
                    categoryName = FileUtils.classifyCategory(ext, mime, file.parentFolder).name,
                    originName = file.origin.name,
                    isStarred = file.isStarred,
                    isInSafeFolder = file.isInSafeFolder,
                    sourceTag = file.sourceTag
                )
                cachedFileDao.upsert(updated)
                updated.toDomain()
            }
        }
    }

    suspend fun importUris(uris: List<Uri>, targetSubfolder: String? = null): List<ManagedFile> = withContext(Dispatchers.IO) {
        val imported = mutableListOf<ManagedFile>()
        for (uri in uris) {
            runCatching {
                val meta = queryUriMetadata(uri)
                val name = meta.first ?: "imported_${UUID.randomUUID().toString().take(6)}"
                val ext = FileUtils.getExtension(name)
                val mime = context.contentResolver.getType(uri) ?: FileUtils.inferMimeType(name)
                val category = FileUtils.classifyCategory(ext, mime, targetSubfolder ?: "Downloads")
                val folderName = targetSubfolder ?: when (category) {
                    FileCategory.IMAGES -> "Images"
                    FileCategory.VIDEOS -> "Videos"
                    FileCategory.AUDIO -> "Audio"
                    FileCategory.ARCHIVES -> "Archives"
                    FileCategory.DOWNLOADS -> "Downloads"
                    FileCategory.DOCUMENTS -> "Documents"
                }
                val destDir = File(vaultRoot, folderName).apply { mkdirs() }
                val destFile = uniqueTargetFile(destDir, name)
                context.contentResolver.openInputStream(uri)?.use { input ->
                    destFile.outputStream().use { output -> input.copyTo(output) }
                } ?: return@runCatching

                val entity = CachedFileEntity(
                    id = destFile.absolutePath,
                    name = destFile.name,
                    extension = ext,
                    mimeType = mime,
                    sizeBytes = destFile.length(),
                    lastModified = destFile.lastModified(),
                    uriString = Uri.fromFile(destFile).toString(),
                    parentFolder = folderName,
                    relativePath = "$folderName/${destFile.name}",
                    categoryName = category.name,
                    originName = FileOrigin.APP_VAULT.name,
                    isStarred = false,
                    isInSafeFolder = false,
                    sourceTag = "Imported"
                )
                cachedFileDao.upsert(entity)
                imported.add(entity.toDomain())
            }
        }
        imported
    }

    suspend fun createQuickTextDocument(
        fileName: String,
        content: String,
        folderName: String = "Documents"
    ): Result<ManagedFile> = withContext(Dispatchers.IO) {
        runCatching {
            val destDir = File(vaultRoot, folderName).apply { mkdirs() }
            val destFile = uniqueTargetFile(destDir, fileName)
            destFile.writeText(content)
            val ext = FileUtils.getExtension(destFile.name)
            val mime = FileUtils.inferMimeType(destFile.name)
            val entity = CachedFileEntity(
                id = destFile.absolutePath,
                name = destFile.name,
                extension = ext,
                mimeType = mime,
                sizeBytes = destFile.length(),
                lastModified = destFile.lastModified(),
                uriString = Uri.fromFile(destFile).toString(),
                parentFolder = folderName,
                relativePath = "$folderName/${destFile.name}",
                categoryName = FileUtils.classifyCategory(ext, mime, folderName).name,
                originName = FileOrigin.APP_VAULT.name,
                isStarred = false,
                isInSafeFolder = false,
                sourceTag = folderName
            )
            cachedFileDao.upsert(entity)
            entity.toDomain()
        }
    }

    suspend fun createFolder(parentRelativePath: String, folderName: String): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanName = folderName.trim().replace("/", "_")
            require(cleanName.isNotBlank()) { "Folder name cannot be empty" }
            val base = if (parentRelativePath.isBlank()) vaultRoot else File(vaultRoot, parentRelativePath)
            val newDir = File(base, cleanName)
            require(!newDir.exists()) { "Folder '$cleanName' already exists" }
            require(newDir.mkdirs()) { "Unable to create folder" }
            newDir
        }
    }

    fun listVaultDirectories(relativePath: String): List<String> {
        val dir = if (relativePath.isBlank()) vaultRoot else File(vaultRoot, relativePath)
        if (!dir.exists() || !dir.isDirectory) return emptyList()
        return dir.listFiles()
            ?.filter { it.isDirectory }
            ?.map { it.name }
            ?.sortedBy { it.lowercase() }
            ?: emptyList()
    }

    suspend fun registerConvertedFile(
        outputFile: File,
        sourceName: String,
        sourceExt: String,
        targetExt: String,
        notes: String
    ): ManagedFile = withContext(Dispatchers.IO) {
        val ext = FileUtils.getExtension(outputFile.name)
        val mime = FileUtils.inferMimeType(outputFile.name)
        val rel = runCatching { outputFile.relativeTo(vaultRoot).path }.getOrDefault("Converted/${outputFile.name}")
        val category = FileUtils.classifyCategory(ext, mime, "Converted")
        val entity = CachedFileEntity(
            id = outputFile.absolutePath,
            name = outputFile.name,
            extension = ext,
            mimeType = mime,
            sizeBytes = outputFile.length(),
            lastModified = outputFile.lastModified(),
            uriString = Uri.fromFile(outputFile).toString(),
            parentFolder = "Converted",
            relativePath = rel,
            categoryName = category.name,
            originName = FileOrigin.APP_VAULT.name,
            isStarred = false,
            isInSafeFolder = false,
            sourceTag = "Converted · ${sourceExt.uppercase()}→${targetExt.uppercase()}"
        )
        cachedFileDao.upsert(entity)
        conversionHistoryDao.insertRecord(
            ConversionRecordEntity(
                sourceName = sourceName,
                sourceFormat = sourceExt.uppercase(),
                targetFormat = targetExt.uppercase(),
                outputName = outputFile.name,
                outputUriString = entity.uriString,
                outputSizeBytes = outputFile.length(),
                timestamp = System.currentTimeMillis(),
                notes = notes
            )
        )
        entity.toDomain()
    }

    suspend fun exportToPublicDownloads(file: ManagedFile): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, file.name)
                    put(MediaStore.Downloads.MIME_TYPE, file.mimeType)
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/VioletFiles")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val destUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: error("Failed to create entry in Downloads")
                resolver.openOutputStream(destUri)?.use { out ->
                    openInputStream(file)?.use { input -> input.copyTo(out) }
                        ?: error("Failed to read source file")
                }
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(destUri, values, null, null)
                "Saved to Downloads/VioletFiles/${file.name}"
            } else {
                val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                val targetDir = File(downloads, "VioletFiles").apply { mkdirs() }
                val destFile = uniqueTargetFile(targetDir, file.name)
                openInputStream(file)?.use { input ->
                    destFile.outputStream().use { out -> input.copyTo(out) }
                } ?: error("Failed to read source file")
                "Saved to ${destFile.absolutePath}"
            }
        }
    }

    suspend fun linkSafTree(treeUri: Uri): Int = withContext(Dispatchers.IO) {
        runCatching {
            context.contentResolver.takePersistableUriPermission(
                treeUri,
                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }.onFailure {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    treeUri,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
        }
        prefsRepository.addLinkedTree(treeUri.toString())
        val starredIds = cachedFileDao.getAllSnapshot().filter { it.isStarred }.map { it.id }.toSet()
        val found = mutableListOf<CachedFileEntity>()
        scanSafTree(treeUri, starredIds, found)
        if (found.isNotEmpty()) {
            cachedFileDao.upsertAll(found)
        }
        found.size
    }

    fun openInputStream(file: ManagedFile): InputStream? {
        return try {
            if (file.uriString.startsWith("content://")) {
                context.contentResolver.openInputStream(Uri.parse(file.uriString))
            } else {
                File(file.uriString.removePrefix("file://")).inputStream()
            }
        } catch (_: Exception) {
            null
        }
    }

    fun resolveLocalTempCopy(file: ManagedFile): File {
        if (!file.uriString.startsWith("content://")) {
            return File(file.uriString.removePrefix("file://"))
        }
        val cacheDir = File(context.cacheDir, "converter_tmp").apply { mkdirs() }
        val temp = File(cacheDir, file.name)
        openInputStream(file)?.use { input ->
            temp.outputStream().use { out -> input.copyTo(out) }
        } ?: error("Unable to open ${file.name}")
        return temp
    }

    fun uniqueTargetFile(directory: File, desiredName: String): File {
        val base = desiredName.substringBeforeLast('.', desiredName)
        val ext = FileUtils.getExtension(desiredName)
        var candidate = File(directory, desiredName)
        var counter = 1
        while (candidate.exists()) {
            val nextName = if (ext.isNotEmpty()) "${base}_($counter).$ext" else "${base}_($counter)"
            candidate = File(directory, nextName)
            counter++
        }
        return candidate
    }

    private fun scanDirectoryRecursively(
        dir: File,
        root: File,
        origin: FileOrigin,
        isSafe: Boolean,
        starredIds: Set<String>,
        out: MutableList<CachedFileEntity>
    ) {
        if (!dir.exists() || !dir.isDirectory) return
        val children = dir.listFiles() ?: return
        for (child in children) {
            if (child.isDirectory) {
                scanDirectoryRecursively(child, root, origin, isSafe, starredIds, out)
            } else if (child.isFile && !child.name.startsWith(".")) {
                val ext = FileUtils.getExtension(child.name)
                val mime = FileUtils.inferMimeType(child.name)
                val parentName = child.parentFile?.name ?: "Vault"
                val rel = runCatching { child.relativeTo(root).path }.getOrDefault(child.name)
                val category = FileUtils.classifyCategory(ext, mime, parentName)
                out.add(
                    CachedFileEntity(
                        id = child.absolutePath,
                        name = child.name,
                        extension = ext,
                        mimeType = mime,
                        sizeBytes = child.length(),
                        lastModified = child.lastModified(),
                        uriString = Uri.fromFile(child).toString(),
                        parentFolder = if (isSafe) "Safe folder" else parentName,
                        relativePath = if (isSafe) "Safe folder/${child.name}" else rel,
                        categoryName = category.name,
                        originName = origin.name,
                        isStarred = starredIds.contains(child.absolutePath),
                        isInSafeFolder = isSafe,
                        sourceTag = if (isSafe) "Safe Folder" else parentName
                    )
                )
            }
        }
    }

    private fun scanSafTree(
        treeUri: Uri,
        starredIds: Set<String>,
        out: MutableList<CachedFileEntity>,
        maxFiles: Int = 400
    ) {
        val rootDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull() ?: return
        val treeLabel = rootDocId.substringAfterLast(':').ifBlank { "Device Folder" }
        val queue = ArrayDeque<Pair<String, String>>()
        queue.add(rootDocId to treeLabel)

        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )

        var count = 0
        while (queue.isNotEmpty() && count < maxFiles) {
            val (docId, currentPath) = queue.removeFirst()
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
            runCatching {
                context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                    val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                    val sizeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                    val modIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)

                    while (cursor.moveToNext() && count < maxFiles) {
                        val childId = cursor.getString(idIdx) ?: continue
                        val name = cursor.getString(nameIdx) ?: "Unnamed"
                        val mime = cursor.getString(mimeIdx) ?: "application/octet-stream"
                        if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                            if (!name.startsWith(".")) {
                                queue.add(childId to "$currentPath/$name")
                            }
                            continue
                        }
                        val size = if (sizeIdx >= 0) cursor.getLong(sizeIdx) else 0L
                        val mod = if (modIdx >= 0) cursor.getLong(modIdx) else System.currentTimeMillis()
                        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
                        val ext = FileUtils.getExtension(name)
                        val resolvedMime = FileUtils.inferMimeType(name, mime)
                        val parentName = currentPath.substringAfterLast('/')
                        val category = FileUtils.classifyCategory(ext, resolvedMime, parentName)
                        val uriStr = docUri.toString()

                        out.add(
                            CachedFileEntity(
                                id = uriStr,
                                name = name,
                                extension = ext,
                                mimeType = resolvedMime,
                                sizeBytes = size,
                                lastModified = mod,
                                uriString = uriStr,
                                parentFolder = parentName,
                                relativePath = "$currentPath/$name",
                                categoryName = category.name,
                                originName = FileOrigin.SAF_TREE.name,
                                isStarred = starredIds.contains(uriStr),
                                isInSafeFolder = false,
                                sourceTag = treeLabel
                            )
                        )
                        count++
                    }
                }
            }
        }
    }

    private fun scanAccessibleMediaStore(
        starredIds: Set<String>,
        out: MutableList<CachedFileEntity>
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val uris = listOf(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI to "Downloads",
            MediaStore.Files.getContentUri("external") to "Device"
        )
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.RELATIVE_PATH
        )
        for ((collectionUri, defaultTag) in uris) {
            runCatching {
                context.contentResolver.query(
                    collectionUri,
                    projection,
                    null,
                    null,
                    "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
                )?.use { cursor ->
                    val idCol = cursor.getColumnIndex(MediaStore.MediaColumns._ID)
                    val nameCol = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                    val mimeCol = cursor.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
                    val sizeCol = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                    val modCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                    val pathCol = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)

                    var limit = 0
                    while (cursor.moveToNext() && limit < 150) {
                        val rowId = cursor.getLong(idCol)
                        val name = cursor.getString(nameCol) ?: continue
                        val mime = cursor.getString(mimeCol) ?: FileUtils.inferMimeType(name)
                        val size = if (sizeCol >= 0) cursor.getLong(sizeCol) else 0L
                        if (size <= 0L) continue
                        val modSec = if (modCol >= 0) cursor.getLong(modCol) else 0L
                        val rel = if (pathCol >= 0) cursor.getString(pathCol) ?: defaultTag else defaultTag
                        val itemUri = ContentUris.withAppendedId(collectionUri, rowId).toString()
                        val ext = FileUtils.getExtension(name)
                        val parent = rel.trimEnd('/').substringAfterLast('/', defaultTag)
                        val category = FileUtils.classifyCategory(ext, mime, parent)

                        out.add(
                            CachedFileEntity(
                                id = itemUri,
                                name = name,
                                extension = ext,
                                mimeType = FileUtils.inferMimeType(name, mime),
                                sizeBytes = size,
                                lastModified = modSec * 1000L,
                                uriString = itemUri,
                                parentFolder = parent,
                                relativePath = "$rel$name",
                                categoryName = category.name,
                                originName = FileOrigin.MEDIA_STORE.name,
                                isStarred = starredIds.contains(itemUri),
                                isInSafeFolder = false,
                                sourceTag = defaultTag
                            )
                        )
                        limit++
                    }
                }
            }
        }
    }

    private fun queryUriMetadata(uri: Uri): Pair<String?, Long> {
        var name: String? = null
        var size = 0L
        val cursor: Cursor? = context.contentResolver.query(uri, null, null, null, null)
        cursor?.use {
            if (it.moveToFirst()) {
                val nameIndex = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIndex = it.getColumnIndex(OpenableColumns.SIZE)
                if (nameIndex >= 0) name = it.getString(nameIndex)
                if (sizeIndex >= 0) size = it.getLong(sizeIndex)
            }
        }
        return name to size
    }

    private fun CachedFileEntity.toDomain(): ManagedFile = ManagedFile(
        id = id,
        name = name,
        extension = extension,
        mimeType = mimeType,
        sizeBytes = sizeBytes,
        lastModified = lastModified,
        uriString = uriString,
        parentFolder = parentFolder,
        relativePath = relativePath,
        category = runCatching { FileCategory.valueOf(categoryName) }.getOrDefault(FileCategory.DOCUMENTS),
        origin = runCatching { FileOrigin.valueOf(originName) }.getOrDefault(FileOrigin.APP_VAULT),
        isStarred = isStarred,
        isInSafeFolder = isInSafeFolder,
        sourceTag = sourceTag
    )
}
