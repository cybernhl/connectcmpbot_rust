package idv.neo.utils

import android.net.Uri
import android.os.Bundle
import android.os.Parcelable
import java.io.Serializable

//fun Map<String, Any?>.toQueryString(): String {
//    return entries.joinToString("&") { "${it.key}=${Uri.encode(it.value?.toString() ?: "")}" }
//}

//fun Map<String, Any?>.toQueryString(): String {
//    return entries.flatMap { (key, value) ->
//        when (value) {
//            is Iterable<*> -> value.map { item -> key to (item?.toString() ?: "") }
//            is Array<*> -> value.map { item -> key to (item?.toString() ?: "") }
//            null -> listOf(key to "")
//            else -> listOf(key to value.toString())
//        }
//    }.joinToString("&") { (key, value) ->
//        "${Uri.encode(key)}=${Uri.encode(value)}"
//    }
//}
//
//fun Map<String, List<String>>.toQueryString(): String {
//    return entries.flatMap { (key, values) ->
//        values.map { value -> key to value }
//    }.joinToString("&") { (key, value) ->
//        "${Uri.encode(key)}=${Uri.encode(value)}"
//    }
//}
//
//fun <K, V> Map<K, V?>.toQueryString(): String {
//    return entries.joinToString("&") {
//        "${it.key.toString()}=${Uri.encode(it.value?.toString() ?: "")}"
//    }
//}
//
//fun <V> Map<String, V?>.toQueryString(): String {
//    return entries.joinToString("&") {
//        "${it.key}=${Uri.encode(it.value?.toString() ?: "")}"
//    }
//}

fun <K, V> Map<K, V?>.toQueryString(): String {
    return entries.flatMap { (key, value) ->
        val keyStr = key.toString()
        when (value) {
            is Iterable<*> -> value.map { item -> keyStr to (item?.toString() ?: "") }
            is Array<*> -> value.map { item -> keyStr to (item?.toString() ?: "") }
            null -> listOf(keyStr to "")
            else -> listOf(keyStr to value.toString())
        }
    }.joinToString("&") { (key, value) ->
        "${Uri.encode(key)}=${Uri.encode(value)}"
    }
}

fun Map<String, Any?>.toBundle(): Bundle {
    val bundle = Bundle()
    for ((key, value) in this) {
        when (value) {
            null -> bundle.putString(key, null) // null只能安全塞進 String
            is Int -> bundle.putInt(key, value)
            is Long -> bundle.putLong(key, value)
            is String -> bundle.putString(key, value)
            is Boolean -> bundle.putBoolean(key, value)
            is Float -> bundle.putFloat(key, value)
            is Double -> bundle.putDouble(key, value)
            is Parcelable -> bundle.putParcelable(key, value)
            is Serializable -> bundle.putSerializable(key, value)
            else -> {
                // 不支援的類型會忽略，可視需要拋例外或記錄
                throw IllegalArgumentException("Unsupported type for key '$key': ${value::class.java}")
            }
        }
    }
    return bundle
}