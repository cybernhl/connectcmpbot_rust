package com.live.lang.di

import org.koin.core.module.Module
import org.koin.core.qualifier.named
import org.koin.dsl.module

public val appInfoModule: Module = module {
    single(named("API_URL")) { "https://api.lang.live/" }
}