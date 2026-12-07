package com.novatv.player.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import coil.load
import com.novatv.player.R
import com.novatv.player.model.VodItem

class DiscoveryDetailActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_discovery_detail)

        val title = intent.getStringExtra("entry_title").orEmpty()
        val overview = intent.getStringExtra("entry_overview").orEmpty()
        val poster = intent.getStringExtra("entry_poster").orEmpty()
        val backdrop = intent.getStringExtra("entry_backdrop").orEmpty()
        val rating = intent.getDoubleExtra("entry_rating", 0.0)
        val year = intent.getStringExtra("entry_year").orEmpty()
        val vod = intent.getSerializableExtra(VodDetailActivity.EXTRA_ITEM) as? VodItem

        findViewById<TextView>(R.id.detailTitle).text = title
        findViewById<TextView>(R.id.detailOverview).text = if (overview.isNotBlank()) overview else "Aucun synopsis disponible."
        findViewById<TextView>(R.id.detailMeta).text = listOf(year, if (rating > 0) String.format("%.1f / 10", rating) else "").filter { it.isNotBlank() }.joinToString(" · ")

        val backdropView = findViewById<ImageView>(R.id.detailBackdrop)
        val posterView = findViewById<ImageView>(R.id.detailPoster)
        if (backdrop.isNotBlank()) backdropView.load(backdrop) { crossfade(true) }
        else if (poster.isNotBlank()) backdropView.load(poster) { crossfade(true) }
        if (poster.isNotBlank()) posterView.load(poster) { crossfade(true) }

        val playBtn = findViewById<Button>(R.id.playButton)
        if (vod != null) {
            playBtn.isVisible = true
            playBtn.setOnClickListener {
                val i = Intent(this, VodDetailActivity::class.java)
                i.putExtra(VodDetailActivity.EXTRA_ITEM, vod)
                startActivity(i)
            }
        } else {
            playBtn.isVisible = false
        }
    }
}
