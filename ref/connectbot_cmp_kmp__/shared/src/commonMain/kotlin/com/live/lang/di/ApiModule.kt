package com.live.lang.di

import com.live.lang.api.LangApi
import de.jensklingenberg.ktorfit.Ktorfit
import org.koin.core.module.Module
import org.koin.dsl.module

public val apiModule: Module = module {
////    single(createdAtStart = false) { get<Ktorfit>().create<LiveApi>() }
//    single() { get<Ktorfit>().create<LangApi>() }
    single(createdAtStart = false) {
        val ktorfitInstance = get<Ktorfit>()
        println("Show Koin get<Ktorfit>() returned class : ${ktorfitInstance::class.simpleName}")
        if (ktorfitInstance !is Ktorfit) {
            throw IllegalStateException("Expected Ktorfit instance but got ${ktorfitInstance::class.simpleName}")
        }
        ktorfitInstance.create<LangApi>()
    }
}