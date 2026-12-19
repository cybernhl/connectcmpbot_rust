package com.live.lang.di

import com.live.lang.BuildConfig
import org.koin.core.module.Module
import org.koin.core.qualifier.named
import org.koin.dsl.module

public val appInfoModule: Module = module {

    single(named("API_URL")) { BuildConfig.API_URL }
}