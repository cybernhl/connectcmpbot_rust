package idv.neo.utils.image

import androidx.compose.ui.geometry.isEmpty
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.CoroutineDispatcher
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.asImageBitmap
import idv.neo.utils.decodeBase64StringToByteArray
import idv.neo.utils.removeBase64DataUriPrefix
import kotlinx.coroutines.withContext
// import idv.neo.utils.log.Log // If you have platform specific logging

/**
 * Actual implementation for Android to decode a Base64 encoded String into an ImageBitmap.
 */
actual suspend fun decodeBase64StringToImageBitmapPlatform(
    base64StringWithPotentialPrefix: String?,
    dispatcher: CoroutineDispatcher
): ImageBitmap? {
    val imageBytes = base64StringWithPotentialPrefix.decodeBase64StringToByteArray() ?: return null

    if (imageBytes.isEmpty()) {
        // Log.w("decodeImage", "Decoded Base64 resulted in an empty byte array for input: ${base64StringWithPotentialPrefix?.take(60)}")
        return null
    }

    return withContext(dispatcher) {
        try {
            BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size)?.asImageBitmap()
        } catch (e: Exception) {
            // Log.e("Android decodeBitmap", "Error decoding Base64 to Android Bitmap: ${e.message}")
            null
        }
    }
}

