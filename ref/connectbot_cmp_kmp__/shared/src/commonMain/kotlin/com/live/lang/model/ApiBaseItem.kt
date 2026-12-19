package com.live.lang.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

//Ref : https://medium.com/@kerry.bisset/kotlin-serialization-json-mistakes-i-made-with-polymorphism-and-more-e8ae367dc90a
@Serializable
public open  class ApiBaseItem<T>(
    @SerialName("ret_code")
    public  val code: Int=-1,
    @SerialName("ret_msg")
    public  val message: String?,
    @SerialName("data")
    public val data: T?

)