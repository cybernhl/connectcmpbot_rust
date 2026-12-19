package com.live.lang.di

import kotlinx.serialization.json.Json
import org.koin.core.module.Module

public val JSON: Json = Json {
//    coerceInputValues = true
    ignoreUnknownKeys = true
//    useAlternativeNames = false
    isLenient = true
    prettyPrint = true
    explicitNulls = false
    encodeDefaults = true
}

expect val NetworkModule : Module//FIXME ktor cio at iOS not support TLS



