package com.live.lang.route

import kotlinx.serialization.Serializable

sealed interface Route  {
    @Serializable
    data object Splash : Route
    @Serializable
    data object AnchorList : Route
    @Serializable
//    data class AnchorLiving(val anchor: Anchor) : Route//FIXME Anchor  could not find any NavType for argument anchor of type com.live.lang.model.Anchor - typeMap received was {}
    data class AnchorLiving(val anchorJson: String) : Route
}


//public enum class RouteTable(public val route: String) {
//    Splash(route = TAG_ROUTE_SPLASH),
//    Anchor(route = TAG_ROUTE_ANCHOR),
//    Live(route = TAG_ROUTE_LIVE)
//}

//typealias  RouteTable = Route
//typealias  Screen = Route