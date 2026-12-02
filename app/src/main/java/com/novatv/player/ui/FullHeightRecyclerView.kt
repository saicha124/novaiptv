package com.novatv.player.ui

import android.content.Context
import android.util.AttributeSet
import android.view.View
import androidx.recyclerview.widget.RecyclerView

/**
 * RecyclerView dont la hauteur s'adapte à l'ensemble de ses éléments, même
 * lorsqu'il est imbriqué dans un ScrollView. Le RecyclerView standard, avec
 * une hauteur en `wrap_content`, ne mesure souvent qu'une partie des enfants
 * dans ce cas de figure, ce qui donne un compteur correct mais un affichage
 * tronqué (ex. « Tous (20) » alors que seules 15 tuiles sont rendues).
 */
class FullHeightRecyclerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : RecyclerView(context, attrs, defStyleAttr) {

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        // On laisse la largeur telle quelle, mais on demande au moteur de
        // mesurer la hauteur jusqu'à la totalité des éléments (AT_MOST avec
        // une borne très grande). Le LayoutManager (GridLayoutManager) fait
        // alors le décompte complet des lignes.
        val expandedHeightSpec = View.MeasureSpec.makeMeasureSpec(
            Int.MAX_VALUE shr 2,
            View.MeasureSpec.AT_MOST
        )
        super.onMeasure(widthSpec, expandedHeightSpec)
    }
}
