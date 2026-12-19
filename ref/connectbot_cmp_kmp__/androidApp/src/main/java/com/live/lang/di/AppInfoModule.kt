package com.live.lang.di

import com.live.lang.app.BuildConfig
import org.koin.core.module.Module
import org.koin.core.qualifier.named
import org.koin.dsl.module

public val appInfoModule: Module = module {
    single(named("API_URL")) { BuildConfig.BASE_URL }
    single(named("API_KEY")) { BuildConfig.API_KEY }
}