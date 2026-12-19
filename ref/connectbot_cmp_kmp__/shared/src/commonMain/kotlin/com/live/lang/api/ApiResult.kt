package com.live.lang.api

//https://stackoverflow.com/questions/34538392/convert-curl-to-retrofit
//https://slack-chats.kotlinlang.org/t/455846/hello-i-try-convert-this-curl-in-kotlin-using-retrofit-2-but
public sealed class ApiResult<T> {
    //public sealed class ApiResult<out T : Any, out U : Any> {
    public companion object {
        public fun <T> loading(arg: T? = null): ApiResult<T> {
//public fun <T> loading(arg: T? = null): ApiResult<T, Nothing> {
            return Loading(arg)
        }

        public fun <T> loaded(): ApiResult<T> {
//            public fun <T> loaded(): ApiResult<T, Nothing> {
            return Loaded()
        }

        public fun <T> exception(throwable: Throwable): ApiResult<T> {
//            public fun <T> exception(throwable: Throwable): ApiResult<Nothing, U> {
            return Exception(throwable)
        }

        public fun <T> success(result: T?): ApiResult<T> {
//            public fun <T> success(result: T?): ApiResult<T, Nothing> {
            return when (result) {
                null -> Empty()
                else -> Success(result)
            }
        }
    }

    public data class Success<T>(val result: T) : ApiResult<T>()

//    public data class Success <T: Any>(val data : T) : ApiResult<T, Nothing>()
//    public data class Error<U : Any>(val rawResponse: U) : ApiResult<Nothing, U>()

    public data class Exception<T>(val throwable: Throwable) : ApiResult<T>()
//    public data class Exception<out U : Any>(val throwable: Throwable) : ApiResult<Nothing, U>()

    public class Empty<T> : ApiResult<T>()
//    public class Empty<T : Any> : ApiResult<T, Nothing>()

    public class Loading<T>(public val arg: T?) : ApiResult<T>()
//public class Loading<out T : Any>(public val arg: T?) : ApiResult<T, Nothing>()

    public class Loaded<T> : ApiResult<T>()
//    public class Loaded<out T : Any> : ApiResult<T, Nothing>()
}