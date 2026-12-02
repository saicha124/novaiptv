package com.novatv.player.ui.adapter

import androidx.recyclerview.widget.RecyclerView

class ScrollSync {

    private val targets = ArrayList<RecyclerView>()
    private var syncing = false

    fun attach(recyclerView: RecyclerView) {
        if (recyclerView.tag == java.lang.Boolean.TRUE) return
        recyclerView.tag = java.lang.Boolean.TRUE
        targets.add(recyclerView)
        recyclerView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (dx == 0 || syncing) return
                syncing = true
                try {
                    // Une rangée sortie de l'écran garde sa liste de programmes
                    // détachée : sans ce nettoyage, le guide finissait par faire
                    // défiler des milliers de vues supprimées (saccades, mémoire
                    // et plantage aléatoire sur les grosses playlists).
                    targets.removeAll { !it.isAttachedToWindow }
                    for (target in targets.toTypedArray()) {
                        if (target !== rv && target.isAttachedToWindow) target.scrollBy(dx, 0)
                    }
                } finally {
                    syncing = false
                }
            }
        })
    }
}
