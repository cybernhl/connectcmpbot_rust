package com.live.lang.di

import kotlinx.serialization.json.Json
import org.koin.dsl.module

val utilsModule = module {
    val JSON: Json = Json {
//    coerceInputValues = true
        ignoreUnknownKeys = true
//    useAlternativeNames = false
        isLenient = true
        prettyPrint = true
        explicitNulls = false
        encodeDefaults = true
    }
    single { JSON }
}