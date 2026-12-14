package com.example.ocr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import com.example.data.repository.TranslationRepository
import com.google.android.gms.tasks.Task
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

enum class OcrScript(val label: String) {
    LATIN("Latin"),
    JAPANESE("Jepang"),
    KOREAN("Korea"),
    CHINESE("Mandarin"),
    DEVANAGARI("Devanagari (Hindi)")
}

data class OcrRecognitionResult(
    val extractedText: String,
    val blockCount: Int,
    val previewBitmap: Bitmap? = null
)

class OcrTextRecognizer {

    private val recognizerCache = ConcurrentHashMap<OcrScript, TextRecognizer>()

    companion object {
        private const val MAX_IMAGE_DIMENSION = 1920

        fun scriptForLanguage(mlKitCode: String): OcrScript {
            return when (mlKitCode) {
                TranslateLanguage.JAPANESE -> OcrScript.JAPANESE
                TranslateLanguage.KOREAN -> OcrScript.KOREAN
                TranslateLanguage.CHINESE -> OcrScript.CHINESE
                TranslateLanguage.HINDI -> OcrScript.DEVANAGARI
                else -> OcrScript.LATIN
            }
        }

        fun isOcrOptimizedForLanguage(mlKitCode: String): Boolean {
            return mlKitCode != TranslateLanguage.ARABIC &&
                mlKitCode != TranslateLanguage.THAI &&
                mlKitCode != TranslateLanguage.RUSSIAN
        }

        fun formatVisionText(visionText: Text): String {
            return visionText.textBlocks
                .map { block -> block.text.trim() }
                .filter { it.isNotEmpty() }
                .joinToString("\n")
                .take(TranslationRepository.MAX_TRANSLATE_CHARS)
        }
    }

    fun getRecognizerForLanguage(mlKitCode: String): TextRecognizer {
        val script = scriptForLanguage(mlKitCode)
        return recognizerCache.computeIfAbsent(script) { targetScript ->
            when (targetScript) {
                OcrScript.LATIN -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                OcrScript.JAPANESE -> TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
                OcrScript.KOREAN -> TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
                OcrScript.CHINESE -> TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
                OcrScript.DEVANAGARI -> TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build())
            }
        }
    }

    suspend fun recognizeFromBitmap(
        bitmap: Bitmap,
        sourceLangCode: String,
        rotationDegrees: Int = 0
    ): Result<OcrRecognitionResult> = withContext(Dispatchers.Default) {
        try {
            val recognizer = getRecognizerForLanguage(sourceLangCode)
            val inputImage = InputImage.fromBitmap(bitmap, rotationDegrees)
            val visionText = recognizer.process(inputImage).awaitTask()
            val formatted = formatVisionText(visionText)
            Result.success(
                OcrRecognitionResult(
                    extractedText = formatted,
                    blockCount = visionText.textBlocks.size,
                    previewBitmap = bitmap
                )
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    suspend fun recognizeFromUri(
        context: Context,
        uri: Uri,
        sourceLangCode: String
    ): Result<OcrRecognitionResult> = withContext(Dispatchers.IO) {
        try {
            val boundedBitmap = loadBoundedBitmap(context, uri)
            val recognizer = getRecognizerForLanguage(sourceLangCode)
            val visionText = if (boundedBitmap != null) {
                recognizer.process(InputImage.fromBitmap(boundedBitmap, 0)).awaitTask()
            } else {
                recognizer.process(InputImage.fromFilePath(context, uri)).awaitTask()
            }
            val formatted = formatVisionText(visionText)
            Result.success(
                OcrRecognitionResult(
                    extractedText = formatted,
                    blockCount = visionText.textBlocks.size,
                    previewBitmap = boundedBitmap
                )
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    private fun loadBoundedBitmap(context: Context, uri: Uri): Bitmap? {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val source = ImageDecoder.createSource(context.contentResolver, uri)
                ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    val width = info.size.width
                    val height = info.size.height
                    val maxDim = maxOf(width, height)
                    if (maxDim > MAX_IMAGE_DIMENSION) {
                        val scale = MAX_IMAGE_DIMENSION.toFloat() / maxDim.toFloat()
                        decoder.setTargetSize(
                            (width * scale).toInt().coerceAtLeast(1),
                            (height * scale).toInt().coerceAtLeast(1)
                        )
                    }
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                }
            } else {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    BitmapFactory.decodeStream(stream, null, bounds)
                }
                var sampleSize = 1
                val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
                while (maxDim / sampleSize > MAX_IMAGE_DIMENSION) {
                    sampleSize *= 2
                }
                val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    BitmapFactory.decodeStream(stream, null, decodeOpts)
                }
            }
        }.getOrNull()
    }

    fun close() {
        recognizerCache.values.forEach { recognizer ->
            runCatching { recognizer.close() }
        }
        recognizerCache.clear()
    }
}

private suspend fun <T> Task<T>.awaitTask(): T = suspendCancellableCoroutine { cont ->
    addOnSuccessListener { result ->
        if (cont.isActive) cont.resume(result)
    }
    addOnFailureListener { exception ->
        if (cont.isActive) cont.resumeWithException(exception)
    }
    addOnCanceledListener {
        cont.cancel()
    }
}
