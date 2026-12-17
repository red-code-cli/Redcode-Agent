package ai.opencode.feature.voice.phonecontrol

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable

@Serializable
data class OcrTextBox(
    val text: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val centerX: Int,
    val centerY: Int,
)

/**
 * On-device ML Kit OCR fallback for reading and tapping UI elements inside WebViews,
 * Canvas/Flutter views, images, or ads where the Accessibility node tree omits labels.
 */
object JarvisScreenOcr {
    private val recognizer by lazy {
        runCatching { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }.getOrNull()
    }

    suspend fun recognize(bitmap: Bitmap, scaleX: Float = 1f, scaleY: Float = 1f): List<OcrTextBox> {
        val client = recognizer ?: return emptyList()
        return runCatching {
            withTimeoutOrNull(2_500L) {
                val image = InputImage.fromBitmap(bitmap, 0)
                val result = client.process(image).await()
                val boxes = mutableListOf<OcrTextBox>()
                for (block in result.textBlocks) {
                    for (line in block.lines) {
                        val box = line.boundingBox ?: continue
                        val label = line.text.trim()
                        if (label.isEmpty()) continue
                        val l = (box.left * scaleX).toInt()
                        val t = (box.top * scaleY).toInt()
                        val r = (box.right * scaleX).toInt()
                        val b = (box.bottom * scaleY).toInt()
                        boxes += OcrTextBox(
                            text = label.take(140),
                            left = l,
                            top = t,
                            right = r,
                            bottom = b,
                            centerX = (l + r) / 2,
                            centerY = (t + b) / 2,
                        )
                    }
                }
                boxes
            }.orEmpty()
        }.getOrDefault(emptyList())
    }

    fun findBestTarget(boxes: List<OcrTextBox>, query: String): OcrTextBox? {
        val needle = query.trim().lowercase()
        if (needle.isEmpty()) return null
        return boxes.firstOrNull { it.text.lowercase() == needle }
            ?: boxes.firstOrNull { it.text.lowercase().contains(needle) }
            ?: boxes.firstOrNull { box ->
                val tokens = needle.split(' ').filter { it.length >= 3 }
                tokens.isNotEmpty() && tokens.all { box.text.lowercase().contains(it) }
            }
    }
}
