package idv.neo.utils.widget

import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector

@Composable
public fun AppBarIcon(icon: ImageVector,    contentDescription: String,action:  Unit) {
    IconButton(onClick = {  action  }) {
        Icon(imageVector = icon ,contentDescription = contentDescription)
    }
}