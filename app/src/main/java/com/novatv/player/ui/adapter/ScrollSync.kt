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
                for (target in targets) {
                    if (target !== rv) target.scrollBy(dx, 0)
                }
                syncing = false
            }
        })
    }
}
