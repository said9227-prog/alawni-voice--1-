package com.alawni.voice.models

import android.content.Context
import android.content.ContentValues
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import com.alawni.voice.utils.CryptoUtils
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import java.io.File

class ModelCatalogRepository(
  private val context: Context,
  private val modelsRootDir: File = File(context.filesDir, "alawni_models"),
) {
  private val moshi: Moshi = Moshi.Builder()
    .addLast(KotlinJsonAdapterFactory())
    .build()

  private val catalogAdapter = moshi.adapter(ModelsCatalogPayload::class.java)
  private val manifestAdapter = moshi.adapter(InstalledModelManifest::class.java)


  fun saveArchiveToDownloads(source: File, displayName: String): Boolean {
    if (!source.exists() || source.length() == 0L) return false
    return runCatching {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val values = ContentValues().apply {
          put(MediaStore.Downloads.DISPLAY_NAME, displayName)
          put(MediaStore.Downloads.MIME_TYPE, "application/x-bzip2")
          put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/Alawni Voice/Model Packages")
          put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
          ?: error("تعذر إنشاء ملف الحزمة في مجلد التنزيلات")
        try {
          context.contentResolver.openOutputStream(uri, "w")!!.use { output ->
            source.inputStream().use { input -> input.copyTo(output) }
          }
          val ready = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
          context.contentResolver.update(uri, ready, null, null)
        } catch (t: Throwable) {
          context.contentResolver.delete(uri, null, null)
          throw t
        }
      } else {
        val folder = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "Alawni Voice/Model Packages")
          .apply { mkdirs() }
        source.copyTo(File(folder, displayName), overwrite = true)
      }
      true
    }.getOrDefault(false)
  }

  fun getImportedDisplayName(uri: Uri): String? =
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
      ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }

  fun copyImportedArchive(uri: Uri, destination: File) {
    destination.parentFile?.mkdirs()
    context.contentResolver.openInputStream(uri)?.use { input ->
      destination.outputStream().use { output -> input.copyTo(output) }
    } ?: error("تعذر فتح ملف الحزمة المحدد")
    if (destination.length() == 0L) {
      destination.delete()
      error("ملف الحزمة فارغ")
    }
  }

  fun loadCatalog(): ModelsCatalogPayload {
    val json = context.assets.open("models_catalog.json").bufferedReader().use { it.readText() }
    return catalogAdapter.fromJson(json)
      ?: error("تعذر قراءة ملف كتالوج النماذج models_catalog.json")
  }

  fun getModelById(modelId: String): SpeechModelSpec? =
    loadCatalog().models.firstOrNull { it.id == modelId }

  fun getModelsRootDir(): File = modelsRootDir.apply { if (!exists()) mkdirs() }

  fun getDownloadsTempDir(): File =
    File(getModelsRootDir(), "downloads").apply { if (!exists()) mkdirs() }

  fun getMultiFileDownloadDir(modelId: String): File =
    File(getDownloadsTempDir(), modelId).apply { if (!exists()) mkdirs() }

  fun getVadDir(): File = File(getModelsRootDir(), "vad").apply { if (!exists()) mkdirs() }

  fun getVadFile(vadSpec: VadDependencySpec): File = File(getVadDir(), vadSpec.fileName)

  fun getModelInstallDir(modelId: String): File = File(getModelsRootDir(), modelId)

  fun getManifestFile(modelId: String): File =
    File(getModelInstallDir(modelId), "alawni_manifest.json")

  fun saveManifest(manifest: InstalledModelManifest) {
    val dir = getModelInstallDir(manifest.modelId).apply { if (!exists()) mkdirs() }
    val manifestFile = File(dir, "alawni_manifest.json")
    manifestFile.writeText(manifestAdapter.toJson(manifest))
  }

  fun loadManifest(modelId: String): InstalledModelManifest? {
    val file = getManifestFile(modelId)
    if (!file.exists()) return null
    return runCatching { manifestAdapter.fromJson(file.readText()) }.getOrNull()
  }

  /**
   * Resolves required ONNX and token files inside an extracted/installed model folder, preferring
   * INT8 quantized models on mid-range ARM64 hardware for optimal RAM and thermal efficiency.
   */
  fun resolveAndVerifyModel(
    spec: SpeechModelSpec,
    vadSpec: VadDependencySpec,
    verifyChecksums: Boolean = true,
  ): Result<ResolvedModelFiles> {
    val installDir = getModelInstallDir(spec.id)
    if (!installDir.exists()) {
      return Result.failure(IllegalStateException("مجلد النموذج غير موجود"))
    }

    val manifest = loadManifest(spec.id)
      ?: return Result.failure(IllegalStateException("ملف التحقق alawni_manifest.json مفقود"))

    val searchRoot = File(installDir, spec.extractedDirName).takeIf { it.exists() && it.isDirectory }
      ?: installDir.listFiles()?.firstOrNull { it.isDirectory && it.name != "test_wavs" }
      ?: installDir

    val allFiles = searchRoot.walkTopDown().filter { it.isFile }.toList()
    val tokens = allFiles.firstOrNull { it.name.endsWith("tokens.txt") && it.length() > 0L }
      ?: return Result.failure(IllegalStateException("ملف tokens.txt مفقود"))

    val vadPath = if (spec.requiresVad) {
      val vadFile = getVadFile(vadSpec)
      if (!vadFile.exists() || vadFile.length() < 100_000L) {
        return Result.failure(IllegalStateException("ملف كاشف الصوت Silero VAD غير مكتمل"))
      }
      vadFile.absolutePath
    } else null

    val engine = spec.resolvedEngineType()
    var encoder: File? = null
    var decoder: File? = null
    var joiner: File? = null
    var singleModel: File? = null
    val bpeVocab = allFiles.firstOrNull { it.name == "bpe.model" && it.length() > 0L }

    when (engine) {
      EngineType.WHISPER_VAD -> {
        encoder = pickModelFile(allFiles, role = "encoder")
          ?: return Result.failure(IllegalStateException("ملف encoder غير مكتمل"))
        decoder = pickModelFile(allFiles, role = "decoder")
          ?: return Result.failure(IllegalStateException("ملف decoder غير مكتمل"))
      }

      EngineType.NEMO_TRANSDUCER_VAD, EngineType.ZIPFORMER_ONLINE -> {
        encoder = pickModelFile(allFiles, role = "encoder")
          ?: return Result.failure(IllegalStateException("ملف encoder غير مكتمل"))
        decoder = pickModelFile(allFiles, role = "decoder")
          ?: return Result.failure(IllegalStateException("ملف decoder غير مكتمل"))
        joiner = pickModelFile(allFiles, role = "joiner")
          ?: return Result.failure(IllegalStateException("ملف joiner غير مكتمل"))
      }

      EngineType.OMNILINGUAL_CTC_VAD, EngineType.NEMO_CTC_VAD -> {
        singleModel = pickModelFile(allFiles, role = "model")
          ?: allFiles.firstOrNull { it.name.endsWith(".int8.onnx", ignoreCase = true) && it.length() > 0L }
          ?: allFiles.firstOrNull { it.name.endsWith(".onnx", ignoreCase = true) && it.length() > 0L }
          ?: return Result.failure(IllegalStateException("ملف model.int8.onnx غير مكتمل"))
      }
    }

    val requiredFiles = buildList {
      if (encoder != null) add(encoder)
      if (decoder != null) add(decoder)
      if (joiner != null) add(joiner)
      if (singleModel != null) add(singleModel)
      if (bpeVocab != null) add(bpeVocab)
      add(tokens)
    }

    for (file in requiredFiles) {
      val relPath = file.relativeTo(installDir).path.replace('\\', '/')
      val expectedSize = manifest.fileSizes[relPath]
      if (expectedSize != null && file.length() != expectedSize) {
        return Result.failure(IllegalStateException("حجم الملف ${file.name} لا يطابق السجل الموثق"))
      }
      if (verifyChecksums) {
        val expectedHash = manifest.fileChecksums[relPath]
          ?: return Result.failure(IllegalStateException("توقيع SHA-256 مفقود للملف ${file.name}"))
        val actualHash = CryptoUtils.sha256(file)
        if (!actualHash.equals(expectedHash, ignoreCase = true)) {
          return Result.failure(IllegalStateException("فشل التحقق من سلامة SHA-256 للملف ${file.name}"))
        }
      }
    }

    return Result.success(
      ResolvedModelFiles(
        modelId = spec.id,
        engineType = engine,
        modelDirPath = searchRoot.absolutePath,
        encoderPath = encoder?.absolutePath.orEmpty(),
        decoderPath = decoder?.absolutePath.orEmpty(),
        joinerPath = joiner?.absolutePath,
        singleModelPath = singleModel?.absolutePath,
        bpeVocabPath = bpeVocab?.absolutePath,
        tokensPath = tokens.absolutePath,
        vadModelPath = vadPath,
      )
    )
  }

  fun deleteModel(modelId: String) {
    val installDir = getModelInstallDir(modelId)
    if (installDir.exists()) {
      installDir.deleteRecursively()
    }
    val partialArchive = File(getDownloadsTempDir(), "$modelId.tar.bz2.part")
    if (partialArchive.exists()) partialArchive.delete()
    val completeArchive = File(getDownloadsTempDir(), "$modelId.tar.bz2")
    if (completeArchive.exists()) completeArchive.delete()
    val multiFileDir = File(getDownloadsTempDir(), modelId)
    if (multiFileDir.exists()) multiFileDir.deleteRecursively()
  }

  fun calculateInstallDiskSize(modelId: String): Long {
    val dir = getModelInstallDir(modelId)
    if (!dir.exists()) return 0L
    return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
  }

  private fun pickModelFile(files: List<File>, role: String): File? {
    val onnxFiles = files.filter {
      it.name.contains(role, ignoreCase = true) &&
        it.name.endsWith(".onnx", ignoreCase = true) &&
        it.length() > 0L
    }
    return onnxFiles.firstOrNull { it.name.endsWith(".int8.onnx", ignoreCase = true) }
      ?: onnxFiles.firstOrNull()
  }
}
