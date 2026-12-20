package com.novatv.player.remote

import com.novatv.player.data.PlaylistConfig
import com.novatv.player.data.PlaylistIo
import com.novatv.player.data.Repo
import com.novatv.player.data.Store
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.BufferedOutputStream
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.Executors

/**
 * Télécommande web : un serveur HTTP minimal sur le port 8970, accessible depuis
 * le téléphone ou l'ordinateur du même réseau. Il sert une page mobile pour
 * ajouter un serveur M3U / Xtream / Stalker, activer une playlist, la supprimer
 * ou exporter les listes (JSON, TXT).
 *
 * Il n'écoute que sur l'adresse locale de la box et exige le code à 4 chiffres
 * affiché à l'écran, sinon n'importe qui sur le Wi-Fi pourrait lire les
 * identifiants des playlists.
 */
object RemoteServer {

    const val PORT = 8970

    /** Cinq codes faux et la télécommande se verrouille cinq minutes. */
    private const val MAX_TRIES = 5
    private const val LOCK_MS = 5 * 60 * 1000L

    @Volatile
    private var server: ServerSocket? = null

    @Volatile
    private var repoRef: Repo? = null

    @Volatile
    var code: String = ""
        private set

    @Volatile
    var url: String = ""
        private set

    @Volatile
    private var failures = 0

    @Volatile
    private var blockedUntil = 0L

    val isRunning: Boolean get() = server?.isClosed == false

    private val pool = Executors.newCachedThreadPool()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Démarre le serveur ; renvoie l'adresse à saisir sur le téléphone. */
    @Synchronized
    fun start(repo: Repo): String {
        if (isRunning && url.isNotBlank()) {
            repoRef = repo
            return url
        }
        val store = repo.store
        code = store.remoteCodeOrCreate()
        failures = 0
        blockedUntil = 0L
        repoRef = repo
        val address = lanAddress()
        val socket = ServerSocket()
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(address, PORT))
        server = socket
        val host = address?.hostAddress
            ?: NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull()?.hostAddress
            ?: "127.0.0.1"
        url = "http://$host:$PORT/?k=$code"
        pool.execute { acceptLoop(socket) }
        return url
    }

    @Synchronized
    fun stop() {
        runCatching { server?.close() }
        server = null
        url = ""
        repoRef = null
        failures = 0
        blockedUntil = 0L
    }

    /** Adresse IPv4 locale, pour éviter d'écouter sur toutes les interfaces.
     *  Repli sur toute adresse IPv4 non boucle si aucune adresse site-local
     *  (192.168.x.x, 10.x.x.x, 172.16-31.x.x) n'est trouvée. */
    fun lanAddress(): Inet4Address? = runCatching {
        val candidates = NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
        candidates.firstOrNull { it.isSiteLocalAddress }
            ?: candidates.firstOrNull()
    }.getOrNull()

    private fun acceptLoop(socket: ServerSocket) {
        while (!socket.isClosed) {
            val client = runCatching { socket.accept() }.getOrNull() ?: break
            pool.execute { runCatching { serve(client) } }
        }
    }

    private data class Request(
        val method: String,
        val target: String,
        val headers: Map<String, String>,
        val body: String
    )

    private fun serve(socket: Socket) {
        socket.use { client ->
            client.soTimeout = 10_000
            val request = readRequest(client.getInputStream()) ?: return
            val out = BufferedOutputStream(client.getOutputStream())
            route(request, out)
            out.flush()
        }
    }

    private fun readRequest(input: InputStream): Request? {
        val head = StringBuilder()
        var last4 = ""
        while (head.length < 65536) {
            val byte = input.read()
            if (byte < 0) return null
            val ch = byte.toChar()
            head.append(ch)
            last4 = (last4 + ch).takeLast(4)
            if (last4 == "\r\n\r\n") break
        }
        val lines = head.toString().split("\r\n")
        val requestLine = lines.firstOrNull()?.split(' ') ?: return null
        if (requestLine.size < 2) return null
        val headers = HashMap<String, String>()
        lines.drop(1).forEach { line ->
            val colon = line.indexOf(':')
            if (colon > 0) {
                headers[line.substring(0, colon).trim().lowercase()] =
                    line.substring(colon + 1).trim()
            }
        }
        val length = headers["content-length"]?.toIntOrNull() ?: 0
        val body = if (length in 1..1_000_000) {
            val buffer = ByteArray(length)
            var read = 0
            while (read < length) {
                val count = input.read(buffer, read, length - read)
                if (count < 0) break
                read += count
            }
            String(buffer, 0, read, Charsets.UTF_8)
        } else {
            ""
        }
        return Request(requestLine[0].uppercase(), requestLine[1], headers, body)
    }

    private fun route(request: Request, out: BufferedOutputStream) {
        val path = request.target.substringBefore('?')
        val query = parseQuery(request.target.substringAfter('?', ""))
        val fields = if (request.method == "POST") parseQuery(request.body) else query
        val given = fields["k"].orEmpty()
        val wait = blockedUntil - System.currentTimeMillis()
        if (wait > 0) {
            respond(out, 429, "text/html; charset=utf-8", blockedPage((wait + 59_999L) / 60_000L))
            return
        }
        if (given != code) {
            failures += 1
            if (failures >= MAX_TRIES) {
                failures = 0
                blockedUntil = System.currentTimeMillis() + LOCK_MS
                respond(out, 429, "text/html; charset=utf-8", blockedPage(LOCK_MS / 60_000L))
            } else {
                respond(
                    out, 403, "text/html; charset=utf-8",
                    codePage(wrong = given.isNotBlank(), remaining = MAX_TRIES - failures)
                )
            }
            return
        }
        failures = 0
        val store = repoRef?.store
        if (store == null) {
            respond(out, 503, "text/plain; charset=utf-8", "Serveur arrêté")
            return
        }
        when {
            path == "/export.json" -> respond(
                out, 200, "application/json; charset=utf-8",
                PlaylistIo.json(store), "novatv-playlists.json"
            )
            path == "/export.txt" -> respond(
                out, 200, "text/plain; charset=utf-8",
                PlaylistIo.txt(store), "novatv-playlists.txt"
            )
            path == "/add" && request.method == "POST" -> {
                val message = addPlaylist(store, fields)
                respond(out, 200, "text/html; charset=utf-8", page(store, message))
            }
            path == "/activate" -> {
                val id = fields["id"].orEmpty()
                store.activatePlaylist(id)
                repoRef?.let { repo ->
                    repo.resetMemory()
                    repo.loadFromCache()
                    scope.launch { runCatching { repo.refresh(includeEpg = false) } }
                }
                respond(out, 200, "text/html; charset=utf-8", page(store, "Playlist activée, mise à jour en cours…"))
            }
            path == "/delete" -> {
                store.deletePlaylist(fields["id"].orEmpty())
                repoRef?.let { repo ->
                    repo.resetMemory()
                    repo.loadFromCache()
                }
                respond(out, 200, "text/html; charset=utf-8", page(store, "Playlist supprimée."))
            }
            else -> respond(out, 200, "text/html; charset=utf-8", page(store, ""))
        }
    }

    private fun addPlaylist(store: Store, fields: Map<String, String>): String {
        val mode = fields["mode"].orEmpty()
        val name = fields["name"].orEmpty().trim()
        val config = when (mode) {
            Store.MODE_XTREAM -> PlaylistConfig(
                name = name,
                mode = Store.MODE_XTREAM,
                host = fields["host"].orEmpty().trim().trimEnd('/'),
                user = fields["user"].orEmpty().trim(),
                pass = fields["pass"].orEmpty()
            )
            Store.MODE_STALKER -> PlaylistConfig(
                name = name,
                mode = Store.MODE_STALKER,
                stalkerUrl = fields["portal"].orEmpty().trim(),
                mac = fields["mac"].orEmpty().trim()
            )
            else -> PlaylistConfig(
                name = name,
                mode = Store.MODE_M3U,
                url = fields["url"].orEmpty().trim(),
                epgUrl = fields["epg"].orEmpty().trim()
            )
        }
        if (!PlaylistIo.valid(config)) return "Formulaire incomplet : vérifie l'adresse du serveur."
        val created = store.addPlaylist(config)
            ?: return "Cette playlist est déjà enregistrée."
        if (store.activePlaylistId.isBlank()) {
            store.activatePlaylist(created.id)
            repoRef?.let { repo ->
                repo.resetMemory()
                scope.launch { runCatching { repo.refresh(includeEpg = false) } }
            }
            return "« ${created.displayName()} » ajoutée et activée."
        }
        return "« ${created.displayName()} » ajoutée."
    }

    private fun parseQuery(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        return raw.split('&').mapNotNull { pair ->
            if (pair.isBlank()) return@mapNotNull null
            val key = pair.substringBefore('=')
            val value = pair.substringAfter('=', "")
            runCatching {
                URLDecoder.decode(key, "UTF-8") to URLDecoder.decode(value, "UTF-8")
            }.getOrNull()
        }.toMap()
    }

    private fun respond(
        out: BufferedOutputStream,
        status: Int,
        contentType: String,
        body: String,
        downloadName: String? = null
    ) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val reason = when (status) {
            200 -> "OK"
            403 -> "Forbidden"
            404 -> "Not Found"
            429 -> "Too Many Requests"
            else -> "Error"
        }
        val header = buildString {
            append("HTTP/1.1 $status $reason\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("Cache-Control: no-store\r\n")
            if (downloadName != null) {
                append("Content-Disposition: attachment; filename=\"$downloadName\"\r\n")
            }
            append("Connection: close\r\n\r\n")
        }
        out.write(header.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
    }

    private fun escape(value: String): String = value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")

    private fun blockedPage(minutes: Long): String = """<!doctype html>
<html lang="fr"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>NovaTV · télécommande bloquée</title>
<style>
body{margin:0;background:#0d0f14;color:#e8eaf0;font-family:system-ui,sans-serif;padding:24px}
h1{font-size:20px;margin:0 0 12px;color:#ff3355}
p{color:#9aa2b1;font-size:15px;line-height:1.5}
</style></head><body>
<h1>NovaTV</h1>
<p>Trop de codes incorrects. La télécommande est bloquée pendant $minutes minute(s).</p>
<p>Attends la fin du blocage, puis saisis le code affiché sur la télévision.</p>
</body></html>"""

    private fun codePage(wrong: Boolean, remaining: Int = MAX_TRIES): String = """<!doctype html>
<html lang="fr"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>NovaTV · télécommande</title>
<style>
body{margin:0;background:#0d0f14;color:#e8eaf0;font-family:system-ui,sans-serif;padding:24px}
h1{font-size:20px;margin:0 0 12px;color:#ff3355}
input,button,select{font-size:16px;padding:10px;border-radius:8px;border:1px solid #2a2f3a;background:#161a22;color:#e8eaf0;width:100%;box-sizing:border-box;margin:4px 0}
button{background:#ff3355;border:0;font-weight:600;color:#fff}
p{color:#9aa2b1;font-size:14px}
</style></head><body>
<h1>NovaTV</h1>
<p>${if (wrong) "Code incorrect. Encore $remaining essai(s) avant blocage." else "Saisis le code affiché sur la télévision."}</p>
<form method="get" action="/">
<input name="k" inputmode="numeric" maxlength="4" placeholder="Code à 4 chiffres" required>
<button type="submit">Ouvrir</button>
</form></body></html>"""

    private fun page(store: Store, message: String): String {
        val key = "k=$code"
        val rows = store.playlists.joinToString("") { playlist ->
            val active = playlist.id == store.activePlaylistId
            val badge = if (active) " · active" else ""
            """<li><div class="name">${escape(playlist.displayName())}$badge</div>
<div class="sub">${escape(playlist.subtitle())}</div>
<div class="actions">
<a class="btn" href="/activate?id=${playlist.id}&amp;$key">Activer</a>
<a class="btn danger" href="/delete?id=${playlist.id}&amp;$key">Supprimer</a>
</div></li>"""
        }.ifBlank { """<li><div class="sub">Aucune playlist enregistrée.</div></li>""" }
        return """<!doctype html>
<html lang="fr"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>NovaTV · playlists</title>
<style>
body{margin:0;background:#0d0f14;color:#e8eaf0;font-family:system-ui,sans-serif;padding:20px 16px 40px}
h1{font-size:20px;margin:0 0 4px;color:#ff3355}
h2{font-size:15px;margin:26px 0 8px;color:#9aa2b1;text-transform:uppercase;letter-spacing:.06em}
p,label{color:#9aa2b1;font-size:14px}
ul{list-style:none;padding:0;margin:0}
li{background:#161a22;border:1px solid #222834;border-radius:12px;padding:12px;margin:8px 0}
.name{font-weight:600}
.sub{color:#8b93a3;font-size:13px;word-break:break-all;margin-top:2px}
.actions{display:flex;gap:8px;margin-top:10px}
.btn{display:inline-block;padding:9px 12px;border-radius:8px;background:#222834;color:#e8eaf0;text-decoration:none;font-size:14px}
.btn.danger{background:#3a1d24;color:#ff8a9b}
input,select,button{font-size:16px;padding:11px;border-radius:10px;border:1px solid #2a2f3a;background:#161a22;color:#e8eaf0;width:100%;box-sizing:border-box;margin:5px 0}
button{background:#ff3355;border:0;font-weight:700;color:#fff}
.row{display:flex;gap:8px}
.row>*{flex:1}
.note{font-size:12px;color:#6d7587;margin-top:14px}
</style></head><body>
<h1>NovaTV</h1>
<p>${if (message.isBlank()) "Gère les playlists de la télévision depuis ce téléphone." else escape(message)}</p>

<h2>Playlists</h2>
<ul>$rows</ul>

<h2>Ajouter un serveur</h2>
<form method="post" action="/add">
<input type="hidden" name="k" value="$code">
<input name="name" placeholder="Nom (facultatif)">
<select name="mode" id="mode" onchange="sync()">
<option value="m3u">Lien M3U / M3U8</option>
<option value="xtream">Xtream Codes</option>
<option value="stalker">Portail Stalker (MAC)</option>
</select>
<div id="f-m3u">
<input name="url" placeholder="https://exemple.com/liste.m3u">
<input name="epg" placeholder="Guide XMLTV (facultatif)">
</div>
<div id="f-xtream" style="display:none">
<input name="host" placeholder="http://hote:8080">
<div class="row"><input name="user" placeholder="Utilisateur"><input name="pass" placeholder="Mot de passe"></div>
</div>
<div id="f-stalker" style="display:none">
<input name="portal" placeholder="http://portail.exemple/c/">
<input name="mac" placeholder="00:1A:79:00:00:00">
</div>
<button type="submit">Ajouter la playlist</button>
</form>

<h2>Sauvegarde</h2>
<div class="actions">
<a class="btn" href="/export.json?$key">Exporter (JSON)</a>
<a class="btn" href="/export.txt?$key">Exporter (TXT)</a>
</div>
<p class="note">Le fichier JSON contient les identifiants en clair : garde-le pour toi.
Télécommande active sur le port $PORT, sur ce Wi-Fi seulement. Elle s'arrête
d'elle-même dès que tu quittes NovaTV sur la télévision.</p>
<script>
function sync(){
  var m=document.getElementById('mode').value;
  document.getElementById('f-m3u').style.display = m==='m3u'?'block':'none';
  document.getElementById('f-xtream').style.display = m==='xtream'?'block':'none';
  document.getElementById('f-stalker').style.display = m==='stalker'?'block':'none';
}
sync();
</script>
</body></html>"""
    }
}
