package com.live.lang

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeContentPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.navigation.compose.rememberNavController
import com.live.lang.navigation.NavigationGraph
import com.live.lang.route.Route
import org.jetbrains.compose.ui.tooling.preview.Preview

@Composable
@Preview
internal fun App() {
    val navController = rememberNavController()
    MaterialTheme {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.onPrimary
        ) {innerPadding ->
            NavigationGraph(
                modifier =Modifier
                    .fillMaxSize()
//                    .padding(innerPadding)
                    .background(MaterialTheme.colorScheme.primaryContainer)
                    .safeContentPadding(),
                navController = navController,
                startDestination = Route.Splash
            )
        }
    }
}