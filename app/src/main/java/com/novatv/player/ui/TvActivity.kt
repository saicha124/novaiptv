package com.novatv.player.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import com.novatv.player.ui.tv.TvColors
import com.novatv.player.ui.tv.TvScreen

class TvActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(color = TvColors.Bg) {
                    TvScreen(
                        onHomeClick = { finish() },
                        onBack = { finish() }
                    )
                }
            }
        }
    }
}