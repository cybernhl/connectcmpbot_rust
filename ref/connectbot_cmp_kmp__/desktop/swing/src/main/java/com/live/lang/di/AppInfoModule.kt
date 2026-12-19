package com.live.lang.di

import com.live.lang.BuildConfig
import com.live.lang.anchor.AnchorsViewModel
import com.live.lang.repository.LangRepository
import org.koin.core.module.Module
import org.koin.core.qualifier.named
import org.koin.dsl.module

public val appInfoModule: Module = module {
    single(named("API_URL")) { BuildConfig.API_URL }
}

public val viewModelModule: Module = module {
    single { AnchorsViewModel(get<LangRepository>()) }
}