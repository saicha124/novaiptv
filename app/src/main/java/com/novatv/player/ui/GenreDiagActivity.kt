package com.novatv.player.ui

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.novatv.player.App
import com.novatv.player.R
import com.novatv.player.data.GenreProbe
import com.novatv.player.data.Repo
import com.novatv.player.databinding.ActivityGenreDiagBinding
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Diagnostic des rails de genre : liste les catégories du portail et, pour
 * Comédie et Drame, le nombre de films lus, le nombre de films français et le
 * nombre finalement gardés. On voit ainsi où la rangée perd ses films.
 */
class GenreDiagActivity : AppCompatActivity() {

    companion object {
        fun intent(context: Context): Intent = Intent(context, GenreDiagActivity::class.java)
    }

    private lateinit var binding: ActivityGenreDiagBinding
    private val repo: Repo by lazy { (application as App).repo }
    private var job: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityGenreDiagBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnDiagRun.setOnClickListener { analyze() }
        binding.btnDiagClose.setOnClickListener { finish() }
        binding.btnDiagRun.requestFocus()
        analyze()
    }

    override fun onDestroy() {
        job?.cancel()
        super.onDestroy()
    }

    private fun analyze() {
        job?.cancel()
        binding.diagBody.removeAllViews()
        binding.diagStatus.text = getString(R.string.genre_diag_running)
        job = lifecycleScope.launch {
            val report = GenreProbe.report(repo) { step ->
                binding.diagStatus.text = step
            }
            if (report.error.isNotBlank()) {
                binding.diagStatus.text = getString(R.string.genre_diag_failed, report.error)
                return@launch
            }
            binding.diagStatus.text = getString(R.string.genre_diag_done, report.categoryCount)
            renderReport(report)
            binding.diagScroll.smoothScrollTo(0, 0)
        }
    }

    private fun renderReport(report: GenreProbe.Report) {
        val body = binding.diagBody
        report.genres.forEach { genre ->
            body.addView(title(genre.name, accent = true))
            body.addView(line(summary(genre)))
            advice(genre).let { body.addView(line(it, dim = true)) }
        }

        body.addView(title("Catégories du portail", accent = false))
        if (report.lines.isEmpty()) {
            body.addView(line("Aucune catégorie de films trouvée.", dim = true))
            return
        }
        report.lines.forEach { row ->
            // Un titre sans marque de genre reste visible : sa place dans la
            // liste du portail explique aussi pourquoi il n'est pas lu.
            val marks = if (row.matched.isEmpty()) "" else "  →  ${row.matched.joinToString(", ")}"
            body.addView(
                line("${row.name} · ${row.total} lus · ${row.french} français$marks", dim = false)
            )
        }
    }

    private fun summary(genre: GenreProbe.Genre): String =
        "${genre.categories} catégorie(s) · ${genre.read} films lus · " +
            "${genre.french} français · ${genre.unique} titres uniques · ${genre.kept} gardés"

    private fun advice(genre: GenreProbe.Genre): String = when {
        genre.categories == 0 ->
            "Aucune catégorie du portail ne porte ce genre : la rangée ne lit que le cache local."
        genre.fallback ->
            "Aucun film français dans ces catégories : la rangée garde tout le catalogue."
        genre.french == 0 ->
            "Les films de ces catégories ne sont pas reconnus comme français."
        genre.unique < GenreProbe.KEEP ->
            "Il manque des films français : ${genre.unique} seulement dans les catégories lues."
        else ->
            "Assez de films français : la rangée se remplit à ${genre.kept}."
    }

    private fun title(text: String, accent: Boolean): TextView =
        TextView(this).apply {
            this.text = text
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(getColor(if (accent) R.color.accent else R.color.text))
            setPadding(0, dp(18), 0, dp(4))
        }

    private fun line(text: String, dim: Boolean = false): TextView =
        TextView(this).apply {
            this.text = text
            textSize = 14f
            setTextColor(getColor(if (dim) R.color.textFaint else R.color.text))
            gravity = Gravity.START
            setPadding(0, dp(2), 0, dp(2))
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
