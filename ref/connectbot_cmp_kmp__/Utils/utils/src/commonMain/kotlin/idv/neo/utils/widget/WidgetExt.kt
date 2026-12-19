package idv.neo.utils.widget

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
public fun Center(content: @Composable () -> Unit) {
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        content()
    }
}

@Composable
public fun LoadingIndicator() {
    Center {
        CircularProgressIndicator()
    }
}

@Composable
public fun ErrorView(message: String) {
    Center { Text(message) }
}

@Composable
public fun SpacerEx(size: Int): Unit = Spacer(Modifier.size(size.dp))