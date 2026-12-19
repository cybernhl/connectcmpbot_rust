package idv.neo.utils

import android.content.Intent
import android.os.Bundle
import android.os.Parcelable
import android.util.Log
import java.io.Serializable

fun Intent.copySupportedExtrasFrom(extras: Bundle) {
    for (key in extras.keySet()) {
        val value = extras.get(key)
        val valueType = value?.javaClass?.name ?: "null"
        Log.e("IntentExt", "Key: $key, Value: $value, Type: $valueType")

        when (value) {
            is Int -> putExtra(key, value)
            is Long -> putExtra(key, value)
            is String -> putExtra(key, value)
            is Boolean -> putExtra(key, value)
            is Float -> putExtra(key, value)
            is Double -> putExtra(key, value)
            is Parcelable -> putExtra(key, value)
            is Serializable -> putExtra(key, value)
            else -> {
                Log.w("IntentExt", "Unsupported extra type for key=$key, value=$value")
            }
        }
    }
}

fun Intent.extrasToMap(): Map<String, String> {
    val map = mutableMapOf<String, String>()
    val extras = this.extras ?: return emptyMap()

    for (key in extras.keySet()) {
        val value = extras.get(key)
        map[key] = value?.toString() ?: ""
    }

    return map
}

//fun Intent.extrasToTypedMap(): Map<String, Any?> {
//    val extras = this.extras ?: return emptyMap()
//    return extras.keySet().associateWith { key -> extras.get(key) }
//}

//fun Intent.extrasToTypedMap(): Map<String, Any?> {
//    return if (this.extras!=null){
//        extras!!.toTypedMap()
//    }else{
//        emptyMap()
//    }
//}

fun Intent.extrasToTypedMap(): Map<String, Any?> {
    return extras?.toTypedMap().orEmpty()
}