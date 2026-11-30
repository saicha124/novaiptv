package com.novatv.player.util

/**
 * Complète les adresses d'affiches envoyées par les portails.
 *
 * Les panneaux Xtream, Stalker et certaines playlists M3U renvoient souvent un
 * simple chemin (`images/affiche.jpg`), une adresse sans protocole
 * (`cdn.exemple.com/affiche.jpg` ou `//cdn.exemple.com/affiche.jpg`) au lieu
 * d'une URL complète. Coil refuse alors l'image et la vignette reste sur son
 * fond. On rapporte ces chemins au serveur de la playlist.
 */
object ImageUrls {

    private val withScheme = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://")

    /** Un hôte sans protocole, suivi d'un chemin : `cdn.exemple.com/x.jpg`. */
    private val hostAndPath =
        Regex("^[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)*\\.[A-Za-z]{2,}(?::\\d+)?/")

    /**
     * @param value adresse renvoyée par le portail
     * @param base racine du serveur de la playlist (`http://hote:port`)
     */
    fun absolute(value: String, base: String?): String {
        val clean = value.trim()
        if (clean.isEmpty()) return ""
        // Adresses locales ou embarquées : rien à compléter.
        if (clean.startsWith("data:", true) ||
            clean.startsWith("content:", true) ||
            clean.startsWith("file:", true) ||
            clean.startsWith("android.resource:", true)
        ) {
            return clean
        }
        if (withScheme.containsMatchIn(clean)) return clean

        val root = base?.trim()?.trimEnd('/').orEmpty()
        // Adresse protocole-relative : on reprend le schéma du serveur.
        if (clean.startsWith("//")) return "${schemeOf(root)}:$clean"
        // Chemin absolu sur le serveur de la playlist.
        if (clean.startsWith("/")) {
            return if (root.isEmpty()) clean else origin(root) + clean
        }
        if (root.isEmpty()) return clean
        // Hôte écrit sans protocole.
        if (hostAndPath.containsMatchIn(clean)) {
            return "${schemeOf(root)}://$clean"
        }
        // Chemin relatif à la racine du serveur.
        return "$root/$clean"
    }

    private fun schemeOf(root: String): String {
        val delimiter = root.indexOf("://")
        if (delimiter <= 0) return "http"
        return root.substring(0, delimiter).lowercase()
    }

    /** `http://hote:port` sans le chemin éventuel. */
    private fun origin(root: String): String {
        val start = root.indexOf("://")
        if (start < 0) return root
        val path = root.indexOf('/', start + 3)
        return if (path < 0) root else root.substring(0, path)
    }
}
