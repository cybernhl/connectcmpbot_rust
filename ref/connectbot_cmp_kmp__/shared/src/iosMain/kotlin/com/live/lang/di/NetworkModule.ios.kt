package com.live.lang.di

import de.jensklingenberg.ktorfit.Ktorfit
import de.jensklingenberg.ktorfit.converter.CallConverterFactory
import de.jensklingenberg.ktorfit.converter.FlowConverterFactory
import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.ContentType
import io.ktor.serialization.kotlinx.KotlinxSerializationConverter
import io.ktor.serialization.kotlinx.json.json
import org.koin.core.qualifier.named
import org.koin.dsl.module

actual val NetworkModule = module {
    single<Ktorfit> {
        ktorfitBuilder(get(named("API_URL")))
    }
}

//Ref : https://blog.csdn.net/jingzz1/article/details/120646631
//Ref : https://github.com/JakeWharton/retrofit2-kotlinx-serialization-converter/issues/58

private fun ktorfitBuilder(api_url: String): Ktorfit {
    return Ktorfit.Builder().apply {
        baseUrl(api_url)
        val client=httpClient(HttpClient(Darwin) {
            install(ContentNegotiation) {
                json(JSON)
//Ref https://slack-chats.kotlinlang.org/t/12970985/io-ktor-client-call-notransformationfoundexception-no-transf
                register(ContentType.Text.Html, KotlinxSerializationConverter(JSON))
            }
            install(HttpTimeout) {
                requestTimeoutMillis = 15000L
                connectTimeoutMillis = 15000L
                socketTimeoutMillis = 15000L
            }
//            install(Logging) {
//                logger = Logger.DEFAULT
////                logger = object : Logger {
////                    override fun log(message: String) {
////                        Log.e(  message)
////                    }
////                }
//                level = LogLevel.ALL
//
//            }
        })
        converterFactories(
            FlowConverterFactory(),
            CallConverterFactory(),
        )
    }.build()
}