package idv.neo.utils

import android.graphics.BitmapFactory
import android.util.Log
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
actual fun ByteArray.toImageBitmap(): ImageBitmap? {
    return runCatching {
        if (this.isEmpty()) {
            Log.w("ByteArray", "Attempting to decode an empty ByteArray.")
            null // 如果 ByteArray 为空，runCatching 块的结果为 null
        } else {
            BitmapFactory.decodeByteArray(this, 0, this.size)
                ?.asImageBitmap() // 如果解码成功且 bitmap 非 null，则转换为 ImageBitmap
        }
    }.onFailure { exception ->
        Log.e("Android", "Error during ByteArray to ImageBitmap conversion: ${exception.message}", exception)
    }.getOrNull() // 成功则返回 ImageBitmap? 或 null (因 isEmpty 或 decodeByteArray 返回 null)，失败则返回 null
}