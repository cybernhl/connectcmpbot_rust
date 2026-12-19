package com.live.lang.di

import com.live.lang.repository.LangRepository
import org.koin.core.module.Module
import org.koin.dsl.module

public val repositoryModule: Module = module {
    single { LangRepository(get()) }
}