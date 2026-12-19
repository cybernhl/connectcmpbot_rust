package com.live.lang.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
public data class Anchor(
    @SerialName("hv")
    val hv: Int,
    @SerialName("img")
    val img: String,
    @SerialName("jump")
    val jump: Jump,
    @SerialName("living")
    var living: Int,
    //Illegal input: Unexpected JSON token at offset 4316: Expected start of the object '{', but had '[' instead at path: $.data.list[2].lt_tag.ios
    //                                                                                                    JSON input: .....05b7208064de5857902eb6","ios":[],"android":[]},"living":1},{.....
//    @SerialName("lt_tag")
//    val ltTag: DefaultTag?,
    @SerialName("nic")
    val nic: String,
    @SerialName("pfid")
    val pfid: Int,
    //Illegal input: Fields [ricon_flag, rimg] are required for type with serial name 'com.live.lang.model.Anchor'
//    @SerialName("ricon_flag")
//    val riconFlag: Int?,
//    @SerialName("rimg")
//    val rimg: String?,
    @SerialName("title")
    val title: String
) {
}