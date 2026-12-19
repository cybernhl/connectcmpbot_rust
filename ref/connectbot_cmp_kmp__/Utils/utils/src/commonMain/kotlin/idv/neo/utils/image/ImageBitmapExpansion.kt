package idv.neo.utils.image

import androidx.compose.ui.graphics.ImageBitmap
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/**
 * Expected function to decode a Base64 encoded String (with potential data URI prefix)
 * into an ImageBitmap. Implementations should perform decoding on a background thread.
 *
 * @param base64StringWithPotentialPrefix The Base64 encoded string, possibly with a data URI prefix.
 * @param dispatcher The CoroutineDispatcher to use for background processing (defaults to Dispatchers.Default).
 * @return An ImageBitmap if decoding is successful and bytes are not empty, null otherwise.
 */
expect suspend fun decodeBase64StringToImageBitmapPlatform(
    base64StringWithPotentialPrefix: String?,
    dispatcher: CoroutineDispatcher = Dispatchers.Default
): ImageBitmap?