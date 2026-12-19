package idv.neo.utils

import androidx.compose.ui.graphics.ImageBitmap
import idv.neo.utils.log.Log
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi


public fun String.containOneOrMore(vararg seg:String):Boolean{
    return seg.any { this.contains(it) }
}

fun stringToMap(input: String): Map<String, Any> {
    val regex = """(\w+)[:=]([^,]+)""".toRegex()
    val matches = regex.findAll(input)
//    if (matches.sumOf { it.groups.size - 1 } * 2 != input.split(',').size * 2) {
//        return emptyMap()
//    }
    if (matches.none()) {
        return emptyMap()
    }

    return matches.associate { matchResult ->
        val (key, value) = matchResult.destructured
        val parsedValue: Any = when {
            value.toIntOrNull() != null -> value.toInt()
            value.toBooleanStrictOrNull() != null -> value.toBooleanStrict()
            else -> value
        }
        key to parsedValue
    }
}

//fun String.toMap(): Map<String, Any> {
//    // 正則驗證整個字串格式 (key:value 或 key=value 的逗號分隔)
//    if (!matches("^(\\w+[:=][^,]+)(,\\w+[:=][^,]+)*$".toRegex())) {
//        return emptyMap()
//    }
//
//    val pairs = split(',')
//    return pairs.associate { pair ->
//        val (key, value) = pair.split("[:=]".toRegex(), 2)
//        val parsedValue = when {
//            value.toIntOrNull() != null -> value.toInt()
//            value.toBooleanStrictOrNull() != null -> value.toBooleanStrict()
//            else -> value
//        }
//        key to parsedValue
//    }
//}

fun String.toMap(): Map<String, Any> = runCatching {
    val trimmed = removeSurrounding("{", "}")
    //    if (!trimmed.matches("^(\\w+[:=][^,]+)(,\\w+[:=][^,]+)*$".toRegex())) {
//        return emptyMap()
//    }
    trimmed.split(",")
        .map { it.trim() } // 去除 key-value 前後空白
        .mapNotNull { entry ->
            val parts = entry.split("[:=]".toRegex(), 2)
            if (parts.size != 2) return@mapNotNull null
            val key = parts[0].trim()
            val rawValue = parts[1].trim()
            val value: Any = when {
                rawValue.toIntOrNull() != null && !rawValue.startsWith("0") -> rawValue.toInt()
                rawValue.toLongOrNull() != null && !rawValue.startsWith("0") -> rawValue.toLong()
                rawValue.equals("true", true) || rawValue.equals("false", true) -> rawValue.toBooleanStrict()
                else -> rawValue
            }
            key to value
        }.toMap()
//  removeSurrounding("{", "}")
//        .split(",")
//        .mapNotNull {
//            val parts = it.split("[:=]".toRegex(), 2)
//            if (parts.size == 2) parts[0].trim() to parts[1].trim() else null
//        }.toMap()
}.getOrElse { emptyMap() }

@OptIn(ExperimentalEncodingApi::class)
fun String.fromBase64(): String {
//    return Base64.decode(this).toString(Charsets.UTF_8)ㄥ
    val decodedBytes: ByteArray = Base64.decode(this)
    return decodedBytes.decodeToString()
}

fun String.maybeBase64Decoded(): String = runCatching {
    fromBase64()
}.getOrElse {
    Log.e("Failed to decode base64: \"$this\"\nException: ${it.message}")
    this
}

fun String.removeBase64DataUriPrefix():String{
    return this.substringAfter("base64,", this).replace("\\s".toRegex(), "")
}

@OptIn(ExperimentalEncodingApi::class)
fun String?.decodeBase64StringToByteArray(): ByteArray? {
    return try {
        if (this.isNullOrBlank()) {
            return null // Handles null, empty, or all-whitespace input
        }
        // 1. 移除常见的数据 URI 前缀 (只取最后一个逗号之后的部分)
        // 2. 移除所有空白字符，以确保输入是纯净的 Base64
        val pureBase64String = this.substringAfterLast(',').replace("\\s".toRegex(), "")

        // 3. 使用 Kotlin 标准库的 Base64 解码
        if (pureBase64String.isEmpty() && this.contains(',')) {
            // 如果逗号后为空，但原始字符串包含逗号，说明可能是有效的空数据
            // 或者根据你的需求，这可能是一个错误或应该返回空字节数组
            return byteArrayOf() // 或者 null，取决于你的业务逻辑
        }
        if (pureBase64String.isEmpty() && !this.contains(',')){
            // 如果原始字符串本身就是空的 (没有逗号，也不是数据URI格式)
            if(this.isEmpty()) return byteArrayOf() // 空字符串解码为空字节数组
        }
        Base64.Default.decode(pureBase64String)
    } catch (e: IllegalArgumentException) {
        // Kotlin 的 Base64.decode 在输入无效时会抛出 IllegalArgumentException
        println("Error decoding Base64 string: ${e.message} for input (first 50 chars): '${this?.take(50)}'")
       null
    } catch (e: Exception) {
        // 捕获其他潜在的异常，例如 substringAfterLast 对空字符串的行为等 (尽管这里不太可能)
        println("Unexpected error during Base64 decoding: ${e.message}")
        null
    }
}

expect  fun String.toImageBitmap(): ImageBitmap?

/**
 * Converts a Base64 image string to a full Data URI.
 * If the input string already starts with "data:image", it's returned as is.
 * Otherwise, it attempts to infer the MIME type based on common Base64 prefixes
 * (JPEG, PNG, GIF) and constructs a Data URI. Defaults to "image/jpeg" if
 * the type cannot be inferred.
 *
 * @return A full Data URI string (e.g., "data:image/png;base64,...")
 *         or the original string if it's already a Data URI.
 *         Returns an empty string if the input is null or blank,
 *         or you could choose to return null or throw an exception based on your needs.
 */
fun String?.toDataUriFromBase64Image(): String {
    if (this.isNullOrBlank()) {
        // Decide what to do with null or blank input.
        // Returning an empty string, null, or throwing an exception are options.
        // For simplicity, let's return an empty string here,
        // but for robustness, returning null might be better if the caller can handle it.
        return ""
    }

    // Check if it's already a Data URI
    if (this.startsWith("data:image", ignoreCase = true)) {
        return this // Already a data URI
    }

    // Attempt to infer mime type or default for a pure Base64 string
    // Note: This prefix checking is a heuristic and not foolproof.
    // A more robust solution might involve actually decoding a small part of the
    // Base64 string to check magic numbers if high accuracy is needed, but that's more complex.
    val mimeType = when {
        // JPEG common prefixes (from JFIF / Exif)
        // /9j/ is very common for JPEG
        this.startsWith("/9j/") -> "image/jpeg"
        // PNG common prefix
        this.startsWith("iVBORw0KGgo=") -> "image/png"
        // GIF common prefixes
        this.startsWith("R0lGODlh") || this.startsWith("R0lGODdh") -> "image/gif"
        // WebP common prefix (RIFF****WEBPVP)
        this.startsWith("UklGR") && this.length > 12 && this.substring(8, 12) == "WEBP" -> "image/webp"
        // SVG common prefix (often starts with <svg or data:image/svg+xml;utf8,<svg...)
        // For pure base64 of SVG, it might start with PHN2Zy (base64 of "<svg")
        this.startsWith("PHN2Zy") -> "image/svg+xml"
        // Add more common prefixes if needed
        else -> "image/png" // Default to PNG as it's a common lossless format,
        // or image/jpeg if you prefer that as a default.
        // Consider if a generic "application/octet-stream" is better if totally unsure.
    }
    return "data:$mimeType;base64,$this"
}

fun String.simpleHashForKey(): String = this.hashCode().toString()

expect fun String.sha256(): String?

fun String.toJsonElement(): JsonElement {
    return Json.parseToJsonElement(this)
}

@OptIn(ExperimentalEncodingApi::class)
fun String?.formatDisplayTimestamp(): String?{
    if (this == null) return null
    // This is a very basic formatter. For robust, localized date/time formatting,
    // consider using kotlinx-datetime library or expect/actual for platform formatters.
    return try {
        // Example: "2023-10-27T10:30:00.123Z" -> "2023-10-27 10:30"
        this
            .replace("T", " ")
            .substringBeforeLast('.', missingDelimiterValue = this.substringBeforeLast('Z')) // Handle missing millis
            .substringBeforeLast(':') // Remove seconds for brevity
    } catch (e: Exception) {
        this // Fallback to original if parsing fails
    }
}