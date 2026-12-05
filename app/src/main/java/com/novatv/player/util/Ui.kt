package com.novatv.player.util

import android.content.Context
import android.os.SystemClock
import android.text.Spannable
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.graphics.Typeface
import android.view.KeyEvent
import android.view.View
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Distance de Levenshtein (tolérance aux fautes de frappe). */
fun levenshtein(a: String, b: String): Int {
    if (a == b) return 0
    if (a.isEmpty()) return b.length
    if (b.isEmpty()) return a.length
    val prev = IntArray(b.length + 1) { it }
    val curr = IntArray(b.length + 1)
    for (i in a.indices) {
        curr[0] = i + 1
        for (j in b.indices) {
            val cost = if (a[i] == b[j]) 0 else 1
            curr[j + 1] = minOf(prev[j + 1] + 1, curr[j] + 1, prev[j] + cost)
        }
        for (j in prev.indices) prev[j] = curr[j]
    }
    return prev[b.length]
}

private val WORD_SPLIT = Regex("[^a-z0-9]+")

fun Context.dp(value: Float): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

fun formatTime(ms: Long): String {
    if (ms <= 0L) return "--:--"
    return SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(ms))
}

fun formatDay(ms: Long): String {
    if (ms <= 0L) return ""
    return SimpleDateFormat("EEE d MMM", Locale.getDefault()).format(Date(ms))
}

fun formatClock(ms: Long): String =
    SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(ms))

fun normalizeName(input: String?): String {
    if (input.isNullOrEmpty()) return ""
    // Évite les regex ICU (lentes sur de longues chaînes) : on retire les
    // marques combinantes à la main, puis on ne garde que a-z0-9.
    val noAccents = Normalizer.normalize(input, Normalizer.Form.NFD)
    val sb = StringBuilder(noAccents.length)
    for (ch in noAccents) {
        if (Character.getType(ch) != Character.NON_SPACING_MARK.toInt()) {
            sb.append(ch)
        }
    }
    val lower = sb.toString().lowercase(Locale.ROOT)
    val out = StringBuilder(lower.length)
    for (ch in lower) {
        if (ch in 'a'..'z' || ch in '0'..'9') out.append(ch)
    }
    return out.toString()
}

fun formatDuration(millis: Long): String {
    val total = (millis / 1000L).coerceAtLeast(0L)
    val hours = total / 3600L
    val minutes = (total % 3600L) / 60L
    val seconds = total % 60L
    return if (hours > 0L) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%d:%02d", minutes, seconds)
    }
}

fun formatSize(bytes: Long): String {
    if (bytes <= 0L) return "0 Mo"
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1024.0) {
        String.format(Locale.getDefault(), "%.1f Go", mb / 1024.0)
    } else {
        String.format(Locale.getDefault(), "%.0f Mo", mb)
    }
}

fun startOfDay(time: Long = System.currentTimeMillis()): Long {
    val calendar = java.util.Calendar.getInstance()
    calendar.timeInMillis = time
    calendar.set(java.util.Calendar.HOUR_OF_DAY, 0)
    calendar.set(java.util.Calendar.MINUTE, 0)
    calendar.set(java.util.Calendar.SECOND, 0)
    calendar.set(java.util.Calendar.MILLISECOND, 0)
    return calendar.timeInMillis
}

fun progressOf(start: Long, stop: Long, now: Long): Float {
    if (stop <= start) return 0f
    val value = (now - start).toFloat() / (stop - start).toFloat()
    return value.coerceIn(0f, 1f)
}

/**
 * Appui long à la télécommande. Le menu n'est ouvert qu'au relâchement de OK :
 * ouvert pendant l'appui, il recevait la fin de la pression et se refermait
 * aussitôt (le bouton « Annuler » du dialogue prenait le clic). Au doigt, rien
 * ne change : le menu s'ouvre dès la détection de l'appui long.
 */
fun View.onTvLongClick(action: () -> Unit) {
    var armedUntil = 0L
    setOnLongClickListener {
        if (isInTouchMode) {
            action()
        } else {
            // Fenêtre courte : une pression relâchée hors délai n'ouvre rien.
            armedUntil = SystemClock.uptimeMillis() + 3_000L
        }
        true
    }
    setOnKeyListener { _, keyCode, event ->
        val center = keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
            keyCode == KeyEvent.KEYCODE_ENTER ||
            keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
        if (!center || armedUntil == 0L) return@setOnKeyListener false
        if (SystemClock.uptimeMillis() > armedUntil) {
            armedUntil = 0L
            return@setOnKeyListener false
        }
        if (event.action != KeyEvent.ACTION_UP) return@setOnKeyListener false
        armedUntil = 0L
        action()
        true
    }
}

/**
 * Met en évidence (gras + couleur accent) les occurrences de [query] dans [text].
 * Recherche insensible à la casse et aux accents. Retourne le texte brut si la
 * requête est vide ou introuvable.
 */
fun highlightMatch(text: String, query: String, color: Int = 0xFFFF3355.toInt()): CharSequence {
    if (query.isBlank()) return text
    val nq = normalizeName(query)
    if (nq.isBlank()) return text
    // Construit la correspondance index normalisé -> index original.
    val normChars = StringBuilder()
    val normToOrig = ArrayList<Int>()
    for ((idx, ch) in text.withIndex()) {
        val noAcc = Normalizer.normalize(ch.toString(), Normalizer.Form.NFD)
        for (c in noAcc) {
            if (Character.getType(c) != Character.NON_SPACING_MARK.toInt()) {
                val low = c.lowercaseChar()
                if (low in 'a'..'z' || low in '0'..'9') {
                    normChars.append(low)
                    normToOrig.add(idx)
                }
            }
        }
        // Si le caractère ne contribue pas, on ne l'ajoute pas (cohérent avec normalizeName).
    }
    val normText = normChars.toString()
    val spannable = SpannableString(text)
    var searchFrom = 0
    while (true) {
        val pos = normText.indexOf(nq, searchFrom)
        if (pos < 0) break
        val startOrig = normToOrig[pos]
        val endOrig = normToOrig[pos + nq.length - 1] + 1
        spannable.setSpan(StyleSpan(Typeface.BOLD), startOrig, endOrig, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        spannable.setSpan(ForegroundColorSpan(color), startOrig, endOrig, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        searchFrom = pos + nq.length
        if (searchFrom >= normText.length) break
    }
    return spannable
}

/**
 * Score de pertinence d'un titre pour une requête : 0 = commence par, 1 = contient,
 * 2 = proche (Levenshtein), 3 = autre. Plus petit = plus pertinent.
 */
fun searchScore(name: String, nq: String): Int {
    val nn = normalizeName(name)
    // Tolérance avancée : correspondance au début d'un mot (pas seulement du titre),
    // et distance de Levenshtein normalisée (accents déjà retirés par normalizeName).
    val wordStart = nq.isNotBlank() && nn.split(WORD_SPLIT).any { it.startsWith(nq) }
    val fuzzy = nq.length >= 3 && levenshtein(nn, nq) <= (if (nq.length >= 6) 2 else 1)
    return when {
        nq.isNotBlank() && nn.startsWith(nq) -> 0
        nq.isNotBlank() && wordStart -> 0
        nq.isNotBlank() && nn.contains(nq) -> 1
        nq.isNotBlank() && fuzzy -> 2
        else -> 3
    }
}

/** Marqueurs de langue précompilés (regex + libellé), pour éviter de recompiler
 * une regex pour chacun des ~7 000 titres affichés. */
private val DETECT_MARKERS: List<Pair<Regex, String>> = listOf(
    "vostfr" to "VOSTFR",
    "vff" to "VFF",
    "vf" to "VF",
    "vost" to "VOST",
    "french" to "FR",
    "français" to "FR",
    "francais" to "FR",
    "english" to "EN",
    "eng" to "EN",
    "arabic" to "AR",
    "arabe" to "AR",
    "spanish" to "ES",
    "español" to "ES",
    "espanol" to "ES",
    "german" to "DE",
    "deutsch" to "DE",
    "italian" to "IT",
    "portuguese" to "PT",
    "turkish" to "TR",
    "russian" to "RU"
).map { (key, label) ->
    Regex("(?i)(?<![\\p{L}])" + Regex.escape(key) + "(?![\\p{L}])") to label
}

/** Codes courts isolés, précompilés. */
private val DETECT_CODES: List<Pair<Regex, String>> = listOf(
    "EN", "AR", "FR", "ES", "DE", "IT", "PT", "TR", "RU"
).map { code ->
    Regex("(?i)(?<![\\p{L}])" + code + "(?![\\p{L}])") to code
}

/** Cache des résultats par texte : les titres se répètent entre les rails. */
private val DETECT_CACHE = java.util.concurrent.ConcurrentHashMap<String, String>()

/**
 * Détecte la langue d'un titre VOD à partir de son nom et de sa catégorie.
 * Retourne un code court (VF, VOSTFR, VFF, EN, AR, FR, ES, DE, IT, PT, TR, RU)
 * ou une chaîne vide si aucune langue n'est détectée.
 */
fun detectLanguage(text: String): String {
    if (text.isBlank()) return ""
    DETECT_CACHE[text]?.let { return it }
    for ((regex, label) in DETECT_MARKERS) {
        if (regex.containsMatchIn(text)) {
            DETECT_CACHE[text] = label
            return label
        }
    }
    for ((regex, code) in DETECT_CODES) {
        if (regex.containsMatchIn(text)) {
            DETECT_CACHE[text] = code
            return code
        }
    }
    DETECT_CACHE[text] = ""
    return ""
}
