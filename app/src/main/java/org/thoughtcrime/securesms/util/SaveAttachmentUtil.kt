/*
 * Copyright 2023 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.util

import android.annotation.SuppressLint
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.core.content.contentValuesOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.signal.core.util.StreamUtil
import org.signal.core.util.logging.Log
import org.signal.core.util.logging.logI
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.mms.PartAuthority
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.concurrent.TimeUnit

/**
 * Helper type to ensure we don't reuse names when downloading a large set of
 * unnamed files. Android is quite slow to update its internal data-sets so reading
 * from them as we're processing and saving attachments won't always give the most
 * up to date information.
 */
private typealias BatchOperationNameCache = HashMap<Uri, HashSet<String>>

object SaveAttachmentUtil {
  private val TAG = Log.tag(SaveAttachmentUtil::class.java)

  suspend fun saveAttachments(attachments: Set<SaveAttachment>): SaveAttachmentsResult {
    check(attachments.isNotEmpty()) { "must pass in at least one attachment" }

    if (!StorageUtil.canWriteToMediaStore()) {
      return SaveAttachmentsResult.ErrorNoWriteAccess
    }

    val nameCache: BatchOperationNameCache = HashMap()

    val (successes, failures) = attachments
      .map { saveAttachment(it, nameCache) }
      .partition { saveResult -> saveResult is SaveAttachmentResult.Success }

    return when {
      failures.isEmpty() -> SaveAttachmentsResult.Success(successesCount = successes.size)
      successes.isEmpty() -> SaveAttachmentsResult.Failure(failuresCount = failures.size)
      else -> SaveAttachmentsResult.PartialSuccess(successesCount = successes.size, failuresCount = failures.size)
    }.logI(TAG, "Save attachments completed (${successes.size} of ${attachments.size} saved successfully).")
  }

  private suspend fun saveAttachment(attachment: SaveAttachment, nameCache: BatchOperationNameCache): SaveAttachmentResult = withContext(Dispatchers.IO) {
    try {
      Log.d("testinglogss", "=== SAVE ATTACHMENT START ===")
      Log.d("testinglogss", "Original attachment.contentType: ${attachment.contentType}")
      Log.d("testinglogss", "Original attachment.fileName: ${attachment.fileName}")
      Log.d("testinglogss", "Original attachment.date: ${attachment.date}")
      Log.d("testinglogss", "Original attachment.uri: ${attachment.uri}")
      
      val contentType: String = MediaUtil.getCorrectedMimeType(attachment.contentType)!!
      Log.d("testinglogss", "Corrected contentType: $contentType")
      
      val generatedFileName = if (attachment.fileName == null) {
        val gen = generateOutputFileName(contentType, attachment.date)
        Log.d("testinglogss", "Generated fileName (no original filename): $gen")
        gen
      } else {
        Log.d("testinglogss", "Using original fileName: ${attachment.fileName}")
        attachment.fileName
      }
      
      val fileName: String = sanitizeOutputFileName(generatedFileName)
      Log.d("testinglogss", "Final sanitized fileName: $fileName")
      
      val outputUri = getMediaStoreContentUriForType(contentType)
      Log.d("testinglogss", "Selected outputUri: $outputUri")
      
      val result: CreateMediaUriResult = createMediaUri(outputUri, contentType, fileName, nameCache)
      val updateValues = ContentValues()
      val mediaUri = result.mediaUri ?: return@withContext SaveAttachmentResult.ErrorSavingFile
      val inputStream = PartAuthority.getAttachmentStream(AppDependencies.application, attachment.uri) ?: return@withContext SaveAttachmentResult.ErrorSavingFile

      var totalBytesWritten = 0L
      val isWavFile = contentType == "audio/wav" || fileName.substringAfterLast('.', "").lowercase() == "wav"
      
      inputStream.use { inStream ->
        if (result.outputUri.scheme == ContentResolver.SCHEME_FILE) {
          FileOutputStream(mediaUri.path).use { outStream ->
            totalBytesWritten = StreamUtil.copy(inStream, outStream).toLong()
            MediaScannerConnection.scanFile(AppDependencies.application, arrayOf(mediaUri.path), arrayOf(contentType), null)
            
            if (isWavFile && totalBytesWritten > 44) {
              Log.d("testinglogss", "Fixing WAV header for file: ${mediaUri.path}, size: $totalBytesWritten")
              fixWavHeader(File(mediaUri.path), totalBytesWritten)
            }
          }
        } else {
          AppDependencies.application.contentResolver.openOutputStream(mediaUri, "w").use { outStream ->
            totalBytesWritten = StreamUtil.copy(inStream, outStream).toLong()
            if (totalBytesWritten > 0) {
              updateValues.put(MediaStore.MediaColumns.SIZE, totalBytesWritten)
            }
          }
          
          if (isWavFile && totalBytesWritten > 44) {
            Log.d("testinglogss", "Fixing WAV header for MediaStore file: $mediaUri, size: $totalBytesWritten")
            fixWavHeaderInMediaStore(mediaUri, totalBytesWritten)
          }
        }
      }

      if (Build.VERSION.SDK_INT > 28) {
        updateValues.put(MediaStore.MediaColumns.IS_PENDING, 0)
      }
      
      val fileExtension = fileName.substringAfterLast('.', "").lowercase()
      val finalMimeType = result.outputUri.let { uri ->
        when {
          uri == StorageUtil.getAudioUri() && (contentType == "audio/wav" || fileExtension == "wav") -> {
            Log.d("testinglogss", "Detected WAV file, ensuring MIME_TYPE is audio/x-wav for playback")
            "audio/x-wav"
          }
          else -> null 
        }
      }
      
      if (finalMimeType != null) {
        Log.d("testinglogss", "Updating MIME_TYPE to: $finalMimeType for proper playback")
        updateValues.put(MediaStore.MediaColumns.MIME_TYPE, finalMimeType)
      }

      if (updateValues.size() > 0) {
        Log.d("testinglogss", "Updating MediaStore entry with values:")
        updateValues.keySet().forEach { key ->
          Log.d("testinglogss", "  - $key: ${updateValues.get(key)}")
        }
        AppDependencies.application.contentResolver.update(mediaUri, updateValues, null, null)
        Log.d("testinglogss", "MediaStore update completed")
      } else {
        Log.d("testinglogss", "No update values to apply")
      }

      val finalResult = if (result.outputUri.lastPathSegment != null) {
        Log.d("testinglogss", "=== SAVE ATTACHMENT SUCCESS ===")
        Log.d("testinglogss", "Final outputUri: ${result.outputUri}")
        Log.d("testinglogss", "Final mediaUri: ${result.mediaUri}")
        SaveAttachmentResult.Success
      } else {
        Log.d("testinglogss", "=== SAVE ATTACHMENT FAILED ===")
        Log.d("testinglogss", "outputUri.lastPathSegment is null")
        SaveAttachmentResult.ErrorSavingFile
      }
      return@withContext finalResult
    } catch (e: IOException) {
      Log.w(TAG, "Failed to save attachment", e)
      Log.d("testinglogss", "=== SAVE ATTACHMENT EXCEPTION ===")
      Log.d("testinglogss", "IOException: ${e.message}")
      e.printStackTrace()
      return@withContext SaveAttachmentResult.ErrorSavingFile
    }
  }

  private fun getMediaStoreContentUriForType(contentType: String): Uri {
    return when {
      contentType.startsWith("video/") -> StorageUtil.getVideoUri()
      contentType.startsWith("audio/") -> StorageUtil.getAudioUri()
      contentType.startsWith("image/") -> StorageUtil.getImageUri()
      else -> StorageUtil.getDownloadUri()
    }
  }

  @SuppressLint("SimpleDateFormat")
  private fun generateOutputFileName(contentType: String, timestamp: Long): String {
    Log.d("testinglogss", "generateOutputFileName() called with contentType: $contentType, timestamp: $timestamp")
    val mimeTypeMap = MimeTypeMap.getSingleton()
    var extension = mimeTypeMap.getExtensionFromMimeType(contentType)
    Log.d("testinglogss", "MimeTypeMap.getExtensionFromMimeType('$contentType') returned: $extension")
    
    if (extension == null) {
      Log.d("testinglogss", "Extension is null, checking contentType: '$contentType'")
      Log.d("testinglogss", "MediaUtil.AUDIO_WAV constant: '${MediaUtil.AUDIO_WAV}'")
      Log.d("testinglogss", "Are they equal? ${contentType == MediaUtil.AUDIO_WAV}")
      
      extension = when (contentType) {
        MediaUtil.AUDIO_WAV, "audio/wav" -> {
          Log.d("testinglogss", "FIX: Mapping audio/wav → wav extension (MimeTypeMap doesn't support this)")
          "wav"
        }
        MediaUtil.AUDIO_AAC, "audio/aac" -> {
          Log.d("testinglogss", "Mapping audio/aac → aac extension")
          "aac"
        }
        MediaUtil.AUDIO_MP4, "audio/mp4" -> {
          Log.d("testinglogss", "Mapping audio/mp4 → m4a extension")
          "m4a"
        }
        else -> {
          Log.d("testinglogss", "No mapping found for contentType '$contentType', using 'attach' as fallback")
          "attach"
        }
      }
      Log.d("testinglogss", "After when statement, extension is: $extension")
    }
    
    Log.d("testinglogss", "Final extension used: $extension")
    val dateFormatter = SimpleDateFormat("yyyy-MM-dd-HH-mm-ss-SSS")
    val base = "signal-${dateFormatter.format(timestamp)}"
    val finalFileName = "$base.$extension"
    Log.d("testinglogss", "Generated filename: $finalFileName")
    return finalFileName
  }

  private fun sanitizeOutputFileName(fileName: String): String {
    return File(fileName).name
  }

  @Throws(IOException::class)
  private fun createMediaUri(outputUri: Uri, contentType: String, fileName: String, nameCache: BatchOperationNameCache): CreateMediaUriResult {
    Log.d("testinglogss", "=== createMediaUri() START ===")
    Log.d("testinglogss", "createMediaUri() - outputUri: $outputUri")
    Log.d("testinglogss", "createMediaUri() - contentType: $contentType")
    Log.d("testinglogss", "createMediaUri() - fileName: $fileName")
    
    val (base, extension) = getFileNameParts(fileName)
    Log.d("testinglogss", "Parsed fileName - base: $base, extension: $extension")
    
    Log.e(TAG, "Creating media uri in $outputUri for file [$fileName] with content type [$contentType]")
    var mimeType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
    Log.d("testinglogss", "MimeTypeMap.getMimeTypeFromExtension('$extension') returned: $mimeType")

    if (MediaUtil.isOctetStream(mimeType) && MediaUtil.isImageOrVideoType(contentType)) {
      Log.d(TAG, "MimeTypeMap returned octet stream for media, changing to provided content type [$contentType] instead.")
      Log.d("testinglogss", "Converting octet-stream to contentType: $contentType")
      mimeType = contentType
    }

    if (MediaUtil.isOctetStream(mimeType)) {
      val oldMimeType = mimeType
      mimeType = when {
        outputUri == StorageUtil.getAudioUri() -> "audio/*"
        outputUri == StorageUtil.getVideoUri() -> "video/*"
        outputUri == StorageUtil.getImageUri() -> "image/*"
        else -> mimeType
      }
      Log.d("testinglogss", "Converted octet-stream MIME type: $oldMimeType -> $mimeType (based on outputUri)")
    }
    
    if (mimeType == null || mimeType == "audio/wav") {
      if (outputUri == StorageUtil.getAudioUri()) {
        val oldMimeType = mimeType
        mimeType = "audio/x-wav"
        Log.d("testinglogss", "FIX: Converting MIME type: $oldMimeType -> $mimeType (for better MediaStore compatibility)")
      } else if (mimeType == null) {
        mimeType = "audio/*"
        Log.d("testinglogss", "FIX: Null MIME type detected, using audio/* as fallback")
      }
    }
    
    Log.d("testinglogss", "Final MIME type before creating ContentValues: $mimeType")

    val contentValues = contentValuesOf(
      MediaStore.MediaColumns.DISPLAY_NAME to fileName,
      MediaStore.MediaColumns.MIME_TYPE to mimeType,
      MediaStore.MediaColumns.DATE_ADDED to TimeUnit.MILLISECONDS.toSeconds(System.currentTimeMillis()),
      MediaStore.MediaColumns.DATE_MODIFIED to TimeUnit.MILLISECONDS.toSeconds(System.currentTimeMillis())
    )

    if (Build.VERSION.SDK_INT > 28) {
      val relativePath = when {
        contentType.startsWith("image/") -> Environment.DIRECTORY_PICTURES + "/Signal"
        contentType.startsWith("video/") -> Environment.DIRECTORY_MOVIES + "/Signal"
        contentType.startsWith("audio/") -> Environment.DIRECTORY_MUSIC + "/Signal"
        else -> Environment.DIRECTORY_DOWNLOADS + "/Signal"
      }
      Log.d("testinglogss", "Setting RELATIVE_PATH: $relativePath (for contentType: $contentType)")
      contentValues.put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
    } else {
      Log.d("testinglogss", "Android version <= 28, not setting RELATIVE_PATH")
    }

    if (Build.VERSION.SDK_INT > 28) {
      var i = 0
      var displayName = fileName

      while (nameCache.pathInCache(outputUri, displayName) || displayNameTaken(outputUri, displayName)) {
        displayName = "$base-${++i}.$extension"
      }

      contentValues.put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
      contentValues.put(MediaStore.MediaColumns.IS_PENDING, 1)
      nameCache.putInCache(outputUri, displayName)
    } else if (outputUri.scheme == ContentResolver.SCHEME_FILE) {
      val outputDirectory = File(outputUri.path!!)
      var outputFile = File(outputDirectory, "$base.$extension")

      var i = 0
      while (nameCache.pathInCache(outputUri, outputFile.path) || outputFile.exists()) {
        outputFile = File(outputDirectory, "$base-${++i}.$extension")
      }

      if (outputFile.isHidden) {
        throw IOException("Specified name would not be visible.")
      }

      nameCache.putInCache(outputUri, outputFile.path)
      return CreateMediaUriResult(outputUri, Uri.fromFile(outputFile))
    } else {
      val dir = getExternalPathForType(contentType) ?: throw IOException("Path for type: $contentType was not available")

      var outputFileName = fileName
      var dataPath = "$dir/$outputFileName"
      var i = 0

      while (nameCache.pathInCache(outputUri, dataPath) || pathTaken(outputUri, dataPath)) {
        Log.d(TAG, "The content exists. Rename and check again.")
        outputFileName = "$base-${++i}.$extension"
        dataPath = "$dir/$outputFileName"
      }

      nameCache.putInCache(outputUri, outputFileName)
      contentValues.put(MediaStore.MediaColumns.DATA, dataPath)
    }

    Log.d("testinglogss", "Attempting to insert into MediaStore:")
    Log.d("testinglogss", "  - outputUri: $outputUri")
    Log.d("testinglogss", "  - DISPLAY_NAME: ${contentValues.getAsString(MediaStore.MediaColumns.DISPLAY_NAME)}")
    Log.d("testinglogss", "  - MIME_TYPE: ${contentValues.getAsString(MediaStore.MediaColumns.MIME_TYPE)}")
    Log.d("testinglogss", "  - RELATIVE_PATH: ${contentValues.getAsString(MediaStore.MediaColumns.RELATIVE_PATH)}")
    
    return try {
      val insertedUri = AppDependencies.application.contentResolver.insert(outputUri, contentValues)
      Log.d("testinglogss", "✓ SUCCESS: Inserted into $outputUri, got URI: $insertedUri")
      CreateMediaUriResult(outputUri, insertedUri)
    } catch (e: RuntimeException) {
      Log.d("testinglogss", "✗ FAILED: Exception inserting into $outputUri")
      Log.d("testinglogss", "  - Exception type: ${e.javaClass.simpleName}")
      Log.d("testinglogss", "  - Exception message: ${e.message}")
      if (e.cause != null) {
        Log.d("testinglogss", "  - Cause: ${e.cause?.javaClass?.simpleName}: ${e.cause?.message}")
      }
      
      if (e is IllegalArgumentException || e.cause is IllegalArgumentException) {
        Log.w(TAG, "Unable to create uri in $outputUri with mimeType [$mimeType]")
        Log.d("testinglogss", "→ FALLBACK: Trying Downloads URI instead")
        Log.d("testinglogss", "  - Current RELATIVE_PATH: ${contentValues.getAsString(MediaStore.MediaColumns.RELATIVE_PATH)}")
        Log.d("testinglogss", "  - Downloads URI: ${StorageUtil.getDownloadUri()}")
       
        if (Build.VERSION.SDK_INT > 28 && outputUri != StorageUtil.getDownloadUri()) {
          val oldRelativePath = contentValues.getAsString(MediaStore.MediaColumns.RELATIVE_PATH)
          contentValues.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Signal")
          Log.d("testinglogss", "  - FIX: Updated RELATIVE_PATH: $oldRelativePath -> ${Environment.DIRECTORY_DOWNLOADS}/Signal")
        }
        
        CreateMediaUriResult(StorageUtil.getDownloadUri(), AppDependencies.application.contentResolver.insert(StorageUtil.getDownloadUri(), contentValues))
      } else {
        throw e
      }
    }
  }

  private fun getExternalPathForType(contentType: String): String? {
    val storage: File? = when {
      contentType.startsWith("video/") -> File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "Signal")
      contentType.startsWith("audio/") -> File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), "Signal")
      contentType.startsWith("image/") -> File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "Signal")
      else -> File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "Signal")
    }

    return storage?.let { ensureExternalPath(storage) }?.absolutePath
  }

  private fun ensureExternalPath(path: File): File? {
    return path.takeIf { path.exists() || path.mkdirs() }
  }

  private fun BatchOperationNameCache.putInCache(outputUri: Uri, dataPath: String) {
    val pathSet: HashSet<String> = this.getOrElse(outputUri) { HashSet() }
    if (!pathSet.add(dataPath)) {
      error("Path already used in data set.")
    }

    this[outputUri] = pathSet
  }

  private fun BatchOperationNameCache.pathInCache(outputUri: Uri, dataPath: String): Boolean {
    return this[outputUri]?.contains(dataPath) ?: return false
  }

  @Throws(IOException::class)
  private fun pathTaken(outputUri: Uri, dataPath: String): Boolean {
    val cursor: Cursor = AppDependencies.application.contentResolver.query(
      outputUri,
      arrayOf(MediaStore.MediaColumns.DATA),
      "${MediaStore.MediaColumns.DATA} = ?",
      arrayOf(dataPath),
      null
    ) ?: throw IOException("Something is wrong with the file name to save")

    return cursor.use { it.moveToFirst() }
  }

  @Throws(IOException::class)
  private fun displayNameTaken(outputUri: Uri, displayName: String): Boolean {
    val cursor: Cursor = AppDependencies.application.contentResolver.query(
      outputUri,
      arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
      "${MediaStore.MediaColumns.DISPLAY_NAME} = ?",
      arrayOf(displayName),
      null
    ) ?: throw IOException("Something is wrong with the displayName to save")

    return cursor.use { it.moveToFirst() }
  }

  private fun getFileNameParts(fileName: String): Pair<String, String> {
    val tokens = fileName.split(Regex("\\.(?=[^\\.]+$)"))

    return Pair(
      tokens[0],
      if (tokens.size > 1) tokens[1] else ""
    )
  }

  private sealed interface SaveAttachmentResult {
    data object Success : SaveAttachmentResult
    data object ErrorSavingFile : SaveAttachmentResult
  }

  sealed interface SaveAttachmentsResult {
    fun getMessage(context: Context): CharSequence

    data class Success(val successesCount: Int) : SaveAttachmentsResult {
      override fun getMessage(context: Context): CharSequence {
        return context.resources.getQuantityText(R.plurals.SaveAttachment_saved_success, successesCount)
      }
    }

    data class PartialSuccess(val successesCount: Int, val failuresCount: Int) : SaveAttachmentsResult {
      override fun getMessage(context: Context): CharSequence {
        val numberFormat = NumberFormat.getInstance()
        return context.resources.getQuantityString(
          R.plurals.SaveAttachment_saved_success_n_failures,
          failuresCount,
          numberFormat.format(failuresCount),
          numberFormat.format(failuresCount + successesCount)
        )
      }
    }

    data class Failure(val failuresCount: Int) : SaveAttachmentsResult {
      override fun getMessage(context: Context): CharSequence {
        return context.resources.getQuantityText(R.plurals.SaveAttachment_error_while_saving_attachments_to_sd_card, failuresCount)
      }
    }

    data object WriteStoragePermissionDenied : SaveAttachmentsResult {
      override fun getMessage(context: Context): CharSequence {
        return context.getString(R.string.AttachmentSaver__unable_to_write_to_external_storage_without_permission)
      }
    }

    data object ErrorNoWriteAccess : SaveAttachmentsResult {
      override fun getMessage(context: Context): CharSequence {
        return context.getString(R.string.SaveAttachment_unable_to_write_to_sd_card_exclamation)
      }
    }
  }


  private fun fixWavHeader(file: File, totalSize: Long) {
    try {
      RandomAccessFile(file, "rw").use { raf ->
        val riff = ByteArray(4)
        raf.readFully(riff)
        if (String(riff) != "RIFF") {
          Log.w(TAG, "File is not a WAV file (missing RIFF header)")
          return
        }
        
        val wave = ByteArray(4)
        raf.readFully(wave)
        if (String(wave) != "WAVE") {
          Log.w(TAG, "File is not a WAV file (missing WAVE identifier)")
          return
        }
        
        val fileSizeMinus8 = totalSize - 8
        val dataChunkSize = totalSize - 44 
        
        Log.d("testinglogss", "WAV file size: $totalSize, fileSizeMinus8: $fileSizeMinus8, dataChunkSize: $dataChunkSize")
        
        raf.seek(4)
        val size1 = fileSizeMinus8.toInt()
        val bytes1 = byteArrayOf(
          (size1 and 0xFF).toByte(),
          ((size1 shr 8) and 0xFF).toByte(),
          ((size1 shr 16) and 0xFF).toByte(),
          ((size1 shr 24) and 0xFF).toByte()
        )
        raf.write(bytes1)
        
        raf.seek(40)
        val size2 = dataChunkSize.toInt()
        val bytes2 = byteArrayOf(
          (size2 and 0xFF).toByte(),
          ((size2 shr 8) and 0xFF).toByte(),
          ((size2 shr 16) and 0xFF).toByte(),
          ((size2 shr 24) and 0xFF).toByte()
        )
        raf.write(bytes2)
        
        Log.d("testinglogss", "WAV header fixed successfully")
      }
    } catch (e: Exception) {
      Log.w(TAG, "Failed to fix WAV header", e)
      Log.d("testinglogss", "Failed to fix WAV header: ${e.message}")
    }
  }

  private fun fixWavHeaderInMediaStore(mediaUri: Uri, totalSize: Long) {
    try {
      val contentResolver = AppDependencies.application.contentResolver
      val fileData = contentResolver.openInputStream(mediaUri)?.use { input ->
        input.readBytes()
      } ?: return
      
      if (fileData.size < 44) {
        Log.w(TAG, "WAV file too small to have valid header")
        return
      }
      
      val riff = String(fileData, 0, 4)
      val wave = String(fileData, 8, 4)
      if (riff != "RIFF" || wave != "WAVE") {
        Log.w(TAG, "File is not a valid WAV file")
        return
      }
      
      val fileSizeMinus8 = totalSize - 8
      val dataChunkSize = totalSize - 44
      
      Log.d("testinglogss", "WAV file size: $totalSize, fileSizeMinus8: $fileSizeMinus8, dataChunkSize: $dataChunkSize")
      
      val buffer = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
      buffer.putInt(fileSizeMinus8.toInt())
      System.arraycopy(buffer.array(), 0, fileData, 4, 4)
      
      buffer.clear()
      buffer.putInt(dataChunkSize.toInt())
      System.arraycopy(buffer.array(), 0, fileData, 40, 4)
      
      contentResolver.openOutputStream(mediaUri, "w")?.use { output ->
        output.write(fileData)
        output.flush()
      }
      
      Log.d("testinglogss", "WAV header fixed successfully in MediaStore")
    } catch (e: Exception) {
      Log.w(TAG, "Failed to fix WAV header in MediaStore", e)
      Log.d("testinglogss", "Failed to fix WAV header in MediaStore: ${e.message}")
    }
  }

  data class SaveAttachment(
    val uri: Uri,
    val contentType: String,
    val date: Long,
    val fileName: String?
  ) {
    init {
      check(date > 0L) { "Date must be greater than zero." }
    }
  }

  private data class CreateMediaUriResult(
    val outputUri: Uri,
    val mediaUri: Uri?
  )
}