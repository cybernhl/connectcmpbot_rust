package com.live.lang.navigation


import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.toRoute
import com.live.lang.di.JSON
import com.live.lang.model.Anchor
import com.live.lang.route.Route
import com.live.lang.ui.anchor.AnchorListScreen
import com.live.lang.ui.live.AnchorLivingScreen
import com.live.lang.ui.splash.SplashScreen


private const val DURATION = 1000

@Composable
fun NavigationGraph(
    navController: NavHostController,
    startDestination: Route,
    modifier: Modifier = Modifier,
) {
    val enterAnim = fadeIn(tween(DURATION))
    val exitAnim = fadeOut(tween(DURATION))

    NavHost(
        modifier = modifier,
        navController = navController,
        startDestination = startDestination,
        enterTransition = { enterAnim },
        exitTransition = { exitAnim },
        popEnterTransition = { enterAnim },
        popExitTransition = { exitAnim },
    ) {
        composable<Route.Splash> {
            SplashScreen(
                onNavigateToAnchorList = {
                    navController.navigate(Route.AnchorList) {
                        popUpTo(Route.Splash) { inclusive = true }
                    }
                }
            )
        }
        composable<Route.AnchorList> {
//            AnchorListScreen(
//                onAnchorClick = { clickedAnchor ->
//                    navController.navigate(Route.AnchorLiving(anchor = clickedAnchor))
//                }
//            )
            AnchorListScreen(
                onAnchorClick = { clickedAnchor: Anchor -> // 明確類型
                    val anchorJsonString = JSON.encodeToString(clickedAnchor) // 使用默認 Json 實例
                    // 或者 val anchorJsonString = appJson.encodeToString(clickedAnchor)
                    navController.navigate(Route.AnchorLiving(anchorJson = anchorJsonString))
                }
            )
        }
        composable<Route.AnchorLiving> { backStackEntry ->
//            val routeArgs = backStackEntry.toRoute<Route.AnchorLiving>()
//            AnchorLivingScreen(
//                anchor = routeArgs.anchor,
//                navController = navController
//            )
            val routeArgs = backStackEntry.toRoute<Route.AnchorLiving>()
            AnchorLivingScreen(
                anchorJson = routeArgs.anchorJson,
                navController = navController
            )
        }
    }
}