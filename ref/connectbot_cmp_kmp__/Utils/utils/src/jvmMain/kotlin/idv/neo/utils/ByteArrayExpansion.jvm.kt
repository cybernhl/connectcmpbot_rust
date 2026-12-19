package idv.neo.utils

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import org.jetbrains.skia.Image as SkiaImage
actual fun ByteArray.toImageBitmap(): ImageBitmap? {
    return runCatching { // 1. 使用 runCatching 捕获 Skia 解码可能抛出的任何异常
        // 2. 首先检查 ByteArray 是否为空
        if (this.isEmpty()) {
            // Log.w("toImageBitmap", "Attempting to decode an empty ByteArray to ImageBitmap.")
            null // 如果为空，则此 runCatching 块的结果为 null
        } else {
            SkiaImage.makeFromEncoded(this).asImageBitmap() // 尝试解码并转换为 ImageBitmap
        }
    }.getOrNull() // 3. 如果 runCatching 成功（包括 isEmpty() 为 true 导致结果为 null 的情况），返回结果；
    // 如果 SkiaImage.makeFromEncoded 抛出异常，返回 null。
}