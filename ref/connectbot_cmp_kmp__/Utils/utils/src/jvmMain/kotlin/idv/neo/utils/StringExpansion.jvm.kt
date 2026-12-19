package idv.neo.utils

import androidx.compose.ui.graphics.ImageBitmap
import idv.neo.utils.log.Log
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

actual fun String.sha256(): String? {
    return try {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val hashBytes = digest.digest(this.toByteArray(Charsets.UTF_8))
        hashBytes.joinToString("") { "%02x".format(it) }
    } catch (e: Exception) {
        null // Handle exceptions like NoSuchAlgorithmException
    }
}

actual fun String.toImageBitmap(): ImageBitmap? {
    return runCatching { // 1. 使用 runCatching 捕获整个过程中的任何异常
        this.decodeBase64StringToByteArray() // 尝试解码为 ByteArray
            ?.toImageBitmap() // 2. 如果 ByteArray 非 null，则尝试转换为 ImageBitmap (使用 Elvis 的安全调用)
        // 如果 decodeBase64StringToByteArray() 返回 null，则 ?.toImageBitmap() 不会被调用，整个表达式也是 null
        // 如果 toImageBitmap() 返回 null，则整个表达式也是 null
    }.getOrNull() // 3. 如果 runCatching 成功，返回结果；如果发生异常，返回 null
}


@OptIn(ExperimentalEncodingApi::class)
fun String.toBase64String(): String {
    return Base64.encode(this.toByteArray(Charsets.UTF_8))
}