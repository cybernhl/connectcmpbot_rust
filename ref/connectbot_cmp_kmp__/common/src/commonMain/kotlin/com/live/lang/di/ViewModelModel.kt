package com.live.lang.di

import com.live.lang.viewmodel.splash.SplashViewModel
import com.live.lang.viewmodel.anchor.AnchorListViewModel
import org.koin.dsl.module
import org.koin.core.module.dsl.singleOf

val viewModelModule = module {
    singleOf(::SplashViewModel)
    singleOf(::AnchorListViewModel)
//    single {
//        val repo: LangRepository = get()
//        AnchorListViewModel(repo)
//    }
}
