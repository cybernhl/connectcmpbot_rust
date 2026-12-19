package idv.neo.utils

import android.net.Uri
import android.os.Bundle
import androidx.compose.ui.graphics.ImageBitmap

fun String.withExtras(extras: Bundle?): String {
    if (extras == null || extras.isEmpty) return this
    val query = extras.keySet().joinToString("&") { key ->
        val encodedValue = Uri.encode(extras.get(key)?.toString() ?: "")
        "${Uri.encode(key)}=$encodedValue"
    }
    return "$this?$query"
}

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
    TODO("Not yet implemented")
}