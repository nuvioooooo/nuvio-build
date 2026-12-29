@file:OptIn(androidx.tv.material3.ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.ui.screens.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.tv.material3.Text
import com.nuvio.tv.core.dub.DubSyncProgress

/** Small "Senkron %45" label in the top right corner while a measurement runs. Takes no focus. */
@Composable
internal fun DubSyncProgressBadge() {
    val percent by DubSyncProgress.percent.collectAsState()
    val value = percent ?: return
    Box(
        modifier = Modifier
            .fillMaxSize()
            .zIndex(3f),
        contentAlignment = Alignment.TopEnd
    ) {
        Text(
            text = "Senkron %$value",
            color = Color.White,
            modifier = Modifier
                .padding(24.dp)
                .background(Color.Black.copy(alpha = 0.7f), RoundedCornerShape(8.dp))
                .padding(horizontal = 14.dp, vertical = 8.dp)
        )
    }
}
