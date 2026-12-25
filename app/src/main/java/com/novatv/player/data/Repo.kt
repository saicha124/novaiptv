package com.novatv.player.data

import android.content.Context
import android.util.Log
import com.novatv.player.model.Channel
import com.novatv.player.model.GroupItem
import com.novatv.player.model.Program
import com.novatv.player.model.VodCategory
import com.novatv.player.model.VodDetails
import com.novatv.player.model.VodEpisode
import com.novatv.player.model.VodItem
import com.novatv.player.playback.CdnHourlyProfile
import com.novatv.player.ui.home.HomeRailBuilder
import com.novatv.player.util.Adult
import com.novatv.player.util.CategoryOrder
import com.novatv.player.util.Doh
import com.novatv.player.util.ImageUrls
import com.novatv.player.util.normalizeName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.util.Locale
import java.util.concurrent.TimeUnit

class Repo(context: Context) {

    val store = Store(context.applicationContext)
    private val appContext = context.applicationContext

    init {
        // Les caches de catégories écrits sans le drapeau « complet » (versions
        // antérieures) peuvent être tronqués : on les jette une fois.
        Thread {
            runCatching { store.migrateCategoryCache() }
            runCatching { store.migrateVodPosterCache() }
            runCatching { store.migrateScopedContent() }
        }.apply { isDaemon = true; name = "novatv-migrate" }.start()
    }

    /**
     * Marque des titres VOD avec l'IPTV qui les a fournis. Favoris et
     * « Reprendre la lecture » peuvent ainsi rester propres à chaque source.
     */
    private fun tagSource(
        list: List<VodItem>,
        playlistId: String = store.activePlaylistId
    ): List<VodItem> = if (playlistId.isBlank()) list else list.map { item ->
        if (item.sourceId.isNullOrBlank()) item.copy(sourceId = playlistId) else item
    }

    /** Compteur d'échecs proxy et fenêtre de repli direct (auto-failover 60 s). */
    @Volatile private var proxyFailCount = 0
    @Volatile private var proxyBypassUntilMs = 0L

    /**
     * Sélecteur de proxy dynamique (HTTP / SOCKS5) : s'applique immédiatement
     * sans redémarrer l'app, contourne toujours les proxies locaux (127.0.0.1)
     * et bascule automatiquement en direct pendant 60 s après 2 échecs.
     */
    private val dynamicProxySelector = object : java.net.ProxySelector() {
        override fun select(uri: java.net.URI?): List<java.net.Proxy> {
            val host = uri?.host?.lowercase(Locale.ROOT).orEmpty()
            if (host.isBlank() || host == "127.0.0.1" || host == "localhost" || host == "::1") {
                return listOf(java.net.Proxy.NO_PROXY)
            }
            if (System.currentTimeMillis() < proxyBypassUntilMs) {
                return listOf(java.net.Proxy.NO_PROXY)
            }
            val proxy = store.activeProxy()
            return if (proxy != null) listOf(proxy) else listOf(java.net.Proxy.NO_PROXY)
        }

        override fun connectFailed(
            uri: java.net.URI?,
            sa: java.net.SocketAddress?,
            ioe: java.io.IOException?
        ) {
            proxyFailCount++
            Log.w("Repo", "Proxy connection failed ($proxyFailCount) for ${uri?.host}: ${ioe?.message}")
            if (proxyFailCount >= 2 && store.activeProxy() != null) {
                proxyFailCount = 0
                proxyBypassUntilMs = System.currentTimeMillis() + 60_000L
                com.novatv.player.util.TimingLog.log("proxy: indisponible -> repli direct 60 s")
            }
        }
    }

    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .callTimeout(180, TimeUnit.SECONDS)
        .proxySelector(dynamicProxySelector)
        // Ordonnanceur par défaut (5 requêtes par hôte) : les middlewares
        // coupent la session quand le portail reçoit une rafale de pages, et la
        // catégorie revenait alors vide. Le nombre de pages demandées en
        // parallèle est aligné sur cette limite (voir Stalker.PAGE_WORKERS).
        .dns(Doh.resolver(store))
        .build()

    /**
     * Client dédié à la lecture : pas de `callTimeout`, avec TCP Window Booster
     * (inspiré de vionix_native : fenêtre de réception agrandie, `tcpNoDelay`,
     * `IPTOS_LOWDELAY`) pour mieux résister aux latences élevées et au bridage
     * FAI, tout en restant léger sur Mi Box S 1ère gén (2 Go RAM).
     */
    private val mediaHttp = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .proxySelector(dynamicProxySelector)
        // HTTP/1.1 forcé pour les flux IPTV (évite les gels HTTP/2 sur certains proxys nginx).
        .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
        .connectionPool(okhttp3.ConnectionPool(8, 5, TimeUnit.MINUTES))
        .dns(Doh.resolver(store))
        .socketFactory(object : javax.net.SocketFactory() {
            private val delegate = getDefault()
            private val rcvBytes = if (store.lowRamDevice) 2 * 1024 * 1024 else 4 * 1024 * 1024
            private fun boost(s: java.net.Socket): java.net.Socket = s.apply {
                runCatching { receiveBufferSize = rcvBytes }
                runCatching { sendBufferSize = 512 * 1024 }
                runCatching { keepAlive = true }
                runCatching { tcpNoDelay = true }
                runCatching { trafficClass = 0x10 }
            }
            override fun createSocket(): java.net.Socket = boost(delegate.createSocket())
            override fun createSocket(host: String, port: Int) = boost(delegate.createSocket(host, port))
            override fun createSocket(host: String, port: Int, localHost: java.net.InetAddress, localPort: Int) =
                boost(delegate.createSocket(host, port, localHost, localPort))
            override fun createSocket(host: java.net.InetAddress, port: Int) = boost(delegate.createSocket(host, port))
            override fun createSocket(host: java.net.InetAddress, port: Int, localHost: java.net.InetAddress, localPort: Int) =
                boost(delegate.createSocket(host, port, localHost, localPort))
        })
        .addInterceptor { chain ->
            val request = chain.request()
            val builder = request.newBuilder()
            playbackHeaders(request.url.host).forEach { (name, value) -> builder.header(name, value) }
            chain.proceed(builder.build())
        }
        // Les liens de stockage redirigent souvent vers un autre CDN : sans ce
        // second passage, le saut perdrait les en-têtes (dont le jeton) et le
        // nouveau serveur répondrait 401. On réapplique le jeu propre à chaque hôte.
        .addNetworkInterceptor { chain ->
            val request = chain.request()
            val builder = request.newBuilder()
            playbackHeaders(request.url.host).forEach { (name, value) -> builder.header(name, value) }
            chain.proceed(builder.build())
        }
        .build()

    /**
     * Client de vérification d'un lien de stockage : on demande un octet du flux
     * avant de lancer la lecture, pour ne pas ouvrir le lecteur sur un 401.
     */
    private val probeHttp = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .callTimeout(6, TimeUnit.SECONDS)
        .proxySelector(dynamicProxySelector)
        .dns(Doh.resolver(store))
        .build()

    /**
     * Variante d'en-têtes retenue par hôte de stockage (0 = sans jeton, 1 = avec).
     * Les liens d'épisodes de certains CDN exigent le jeton du portail là où les
     * films n'en ont pas besoin : on garde le choix fait à la vérification.
     */
    private val storageAuth = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /**
     * En-têtes que le portail attache lui-même au lien d'un stockage
     * (`http://…|User-Agent=…`), par hôte. Les CDN d'épisodes refusent le MAG200
     * générique en 401 alors qu'ils acceptent l'agent annoncé par `create_link`.
     */
    private val streamHeaders = java.util.concurrent.ConcurrentHashMap<String, Map<String, String>>()

    /** Jeu d'en-têtes retenu par hôte : 0 = complet, 1 = sans cookie/jeton, 2 = minimal. */
    private val mediaMode = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /**
     * Profil et playlist dont [storageAuth], [streamHeaders] et [mediaMode]
     * sont chargés, plus l'empreinte de la source (portail, MAC). Dès que l'un
     * change, l'état mémorisé est rechargé depuis les préférences, qui ignorent
     * l'état d'un ancien portail.
     */
    /**
     * En-têtes de lecture pour un hôte : le jeu retenu par la dernière
     * vérification réussie est réutilisé tel quel, au lieu de retenter un
     * profil que ce stockage a déjà refusé (401 au premier essai).
     */
    private fun playbackHeaders(host: String?): Map<String, String> =
        mediaHeaders(host, host?.let { mediaMode[it] } ?: 0)

    /** Débit mesuré par hôte, gardé une heure (kb/s et instant de la mesure). */
    private val speedCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Long>>()

    /** Débit connu pour cet hôte, 0 si la mesure est trop ancienne. */
    fun cachedSpeed(host: String): Long {
        if (host.isBlank()) return 0L
        val entry = speedCache[host] ?: return 0L
        if (System.currentTimeMillis() - entry.second > 3_600_000L) {
            speedCache.remove(host)
            return 0L
        }
        return entry.first
    }

    /** Retient le débit mesuré pour cet hôte pendant une heure. */
    fun rememberSpeed(host: String, kbps: Long) {
        if (host.isNotBlank() && kbps > 0L) {
            speedCache[host] = kbps to System.currentTimeMillis()
        }
    }

    @Volatile
    private var hostStateOwner = ""

    private val hostStateLock = Any()

    /**
     * Charge l'état des hôtes mémorisé pour la playlist active. Il est persisté
     * par playlist : sans lui, chaque lancement réessayait le lien avec le
     * mauvais jeu d'en-têtes (401) avant de retrouver le bon, ce qui coûtait
     * une requête de vérification supplémentaire.
     */
    private fun ensureHostState() {
        val owner = Store.currentProfile + "|" + store.activePlaylistId
        if (owner == hostStateOwner) return
        synchronized(hostStateLock) {
            if (owner == hostStateOwner) return
            storageAuth.clear()
            storageAuth.putAll(store.readStorageAuth())
            streamHeaders.clear()
            streamHeaders.putAll(store.readStreamHeaders())
            mediaMode.clear()
            mediaMode.putAll(store.readMediaModes())
            hostStateOwner = owner
        }
    }

    private fun persistStorageAuth() {
        runCatching { store.writeStorageAuth(HashMap(storageAuth)) }
    }

    private fun persistStreamHeaders() {
        runCatching { store.writeStreamHeaders(HashMap(streamHeaders)) }
    }

    private fun persistMediaModes() {
        runCatching { store.writeMediaModes(HashMap(mediaMode)) }
    }

    /** Liste brute de la playlist : passer par [visibleChannels] pour l'affichage. */
    @Volatile
    private var channels: List<Channel> = emptyList()

    /**
     * Playlist à laquelle appartiennent [channels] et [epg]. Tant que cette
     * valeur ne correspond pas à l'IPTV active, aucune chaîne de l'ancienne
     * source n'est servie à l'interface.
     */
    @Volatile
    private var memoryPlaylistId: String = ""

    /** Mémoire de [visibleChannels], avec l'empreinte des données qui la composent. */
    private var visibleCache: List<Channel>? = null
    private var visibleCacheKey: String = ""

    /** Sélection de chaînes utile à l'accueil (françaises en direct + sport),
     *  pour éviter de charger les 7068 chaînes sur l'écran d'accueil. */
    @Volatile
    private var homeChannels: List<Channel> = emptyList()
    @Volatile
    private var homeChannelsOwner: String = ""

    /** Une playlist est chargée en mémoire (même si tout est masqué). */
    val hasChannels: Boolean get() = loadedForActivePlaylist() && channels.isNotEmpty()

    /** Nombre de chaînes réellement visibles, pour les compteurs de l'interface. */
    val channelCount: Int get() = visibleChannels().size

    @Volatile
    var epg: Map<String, List<Program>> = emptyMap()
        private set

    @Volatile
    private var epgAliases: Map<String, List<String>> = emptyMap()

    private val epgVersionCounter = java.util.concurrent.atomic.AtomicInteger(0)

    /** Cache du guide par chaîne, invalidé à chaque nouvelle version de l'EPG. */
    @Volatile
    private var programsCacheVersion = -1
    private val programsCache = java.util.concurrent.ConcurrentHashMap<String, List<Program>>()

    /**
     * Index inverse des alias XMLTV : nom normalisé -> clé EPG. Évite le scan
     * O(n) de [epgAliases] à chaque [programsFor] (cache manqué), qui figeait
     * l'écran sur les portails à plusieurs milliers de chaînes.
     */
    @Volatile
    private var aliasIndex: Map<String, String> = emptyMap()

    /**
     * Alias XMLTV déjà normalisés (nom normalisé -> clé EPG). Le repli
     * « contient » parcourt cette liste au lieu de re-normaliser des milliers
     * de noms à chaque chaîne sans guide : c'était le gel de plusieurs secondes
     * sur les portails qui exposent beaucoup d'alias.
     */
    @Volatile
    private var aliasNorm: List<Pair<String, String>> = emptyList()

    /**
     * Incrémenté à chaque guide installé, même si le nombre de chaînes et la
     * taille du guide ne changent pas. Les écrans s'en servent pour invalider
     * leurs cache sans comparer tout le contenu.
     */
    val epgVersion: Int get() = epgVersionCounter.get()

    private fun replaceEpg(value: Map<String, List<Program>>, aliases: Map<String, List<String>> = emptyMap()) {
        epg = value
        if (aliases.isNotEmpty()) epgAliases = aliases
        // Index des alias pour une recherche O(1) (exacte) au lieu d'un scan.
        val index = LinkedHashMap<String, String>()
        epgAliases.forEach { (key, names) ->
            names.forEach { name ->
                val normalized = normalizeName(name)
                if (normalized.isNotEmpty() && !index.containsKey(normalized)) {
                    index[normalized] = key
                }
            }
        }
        aliasIndex = index
        aliasNorm = index.entries.map { it.key to it.value }
        epgVersionCounter.incrementAndGet()
    }

    @Volatile
    var loaded: Boolean = false
        private set

    @Volatile
    var lastError: String? = null
        private set

    @Volatile
    private var stalkerSession: Stalker.Session? = null

    /** Dernière URL de chargement Stalker qui a fonctionné : permet de rouvrir
     *  la session sans re-sonder toutes les adresses candidates (plus rapide). */
    @Volatile
    private var lastLoadUrl: String = ""

    /** Client HTTP du catalogue (API du portail, pas les flux). */
    fun httpClient(): OkHttpClient = http

    /** Client des flux média : en-têtes à jour, sans limite de durée d'appel. */
    fun mediaClient(): OkHttpClient = mediaHttp

    /**
     * Client des flux quand plusieurs écrans lisent en même temps. OkHttp ne
     * laisse par défaut que 5 requêtes parallèles par hôte : les playlists HLS
     * des tuiles attendent leur tour et les flux se figent à chaque segment.
     */
    private val mediaFanoutHttp = mediaHttp.newBuilder()
        .dispatcher(
            okhttp3.Dispatcher().apply {
                maxRequests = 64
                maxRequestsPerHost = 32
            }
        )
        .connectionPool(okhttp3.ConnectionPool(24, 5, TimeUnit.MINUTES))
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    /** Client dédié au multi-écrans (requêtes parallèles par hôte). */
    fun mediaFanoutClient(): OkHttpClient = mediaFanoutHttp

    /** Journal des images, affiché et exporté depuis les réglages. */
    val imageDiagnostics = ImageDiagnostics()

    /**
     * Client des images (affiches, vignettes, logos) : même résolution DNS que
     * le catalogue, un agent neutre de l'application partout — Coil annonce le
     * sien, que les panneaux Xtream et M3U refusent souvent en 403 — et les
     * identifiants Stalker (cookie, MAC, jeton) sur le seul portail et les
     * stockages qu'il a annoncés. Un CDN d'affiches ne reçoit donc jamais la
     * session, quelle que soit la source.
     */
    private val imageHttp = http.newBuilder()
        // Ordonnanceur et réserve de connexions propres : une grille d'affiches
        // lance des centaines de requêtes, qui occupaient sinon les places du
        // client du catalogue et retardaient l'ouverture d'une catégorie.
        .dispatcher(
            okhttp3.Dispatcher().apply {
                maxRequests = 48
                maxRequestsPerHost = 8
            }
        )
        .connectionPool(okhttp3.ConnectionPool(16, 5, TimeUnit.MINUTES))
        .addInterceptor { chain ->
            val original = chain.request()
            val retried = original.tag(PortalHeadersTried::class.java) != null
            // Rien à envoyer sur un CDN d'affiches : la requête ne porte alors
            // que l'agent de l'app, et un échec n'a aucune raison d'être rejoué.
            val portalHeaders = if (retried) emptyMap()
            else imageSessionHeaders(original.url.host)
            val request = original.newBuilder()
                .header("User-Agent", appUserAgent)
                .apply { portalHeaders.forEach { (name, value) -> header(name, value) } }
                .build()
            val response = try {
                chain.proceed(request)
            } catch (error: java.io.IOException) {
                imageDiagnostics.record(
                    host = original.url.host,
                    path = original.url.encodedPath,
                    code = 0,
                    sentHeaders = if (retried) emptySet() else portalHeaders.keys,
                    retried = retried,
                    sourceMode = store.sourceMode
                )
                throw error
            }
            imageDiagnostics.record(
                host = original.url.host,
                path = original.url.encodedPath,
                code = response.code,
                sentHeaders = if (retried) emptySet() else portalHeaders.keys,
                retried = retried,
                sourceMode = store.sourceMode
            )
            // Un stockage peut lui aussi refuser le cookie, le MAC ou le jeton
            // du portail (401/403, voire 404). On retente une fois la même
            // adresse sans ces en-têtes, en gardant l'agent de l'application.
            if (retried || portalHeaders.isEmpty() || response.isSuccessful ||
                response.code !in 400..499
            ) {
                return@addInterceptor response
            }
            response.close()
            chain.proceed(
                original.newBuilder()
                    .header("User-Agent", appUserAgent)
                    .tag(PortalHeadersTried::class.java, PortalHeadersTried)
                    .build()
            )
        }
        .build()

    /** Agent neutre de l'application : ni VLC, ni boîtier MAG, ni Coil. */
    private val appUserAgent: String by lazy {
        val version = runCatching {
            appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName
        }.getOrNull().orEmpty()
        if (version.isBlank()) "NovaTV (Android)" else "NovaTV/$version (Android)"
    }

    /** Client à installer dans Coil pour les affiches et les logos. */
    fun imageClient(): OkHttpClient = imageHttp

    /** Agent envoyé avec chaque image, affiché dans le diagnostic. */
    val imageAgent: String get() = appUserAgent

    /** Marque une requête d'image déjà retentée sans les en-têtes du portail. */
    private object PortalHeadersTried

    /**
     * Hôtes qui peuvent recevoir les en-têtes Stalker : le portail et ses
     * sous-domaines, plus les stockages que le portail a lui-même annoncés par
     * `create_link`. Une affiche servie par un autre CDN reste une requête
     * publique.
     */
    private fun trustedPortalHost(host: String?): Boolean {
        if (host == null || store.sourceMode != Store.MODE_STALKER) return false
        ensureHostState()
        val portalHost = runCatching { java.net.URL(store.stalkerUrl).host }
            .getOrNull()?.lowercase(Locale.ROOT) ?: return false
        val target = host.lowercase(Locale.ROOT)
        if (target == portalHost || target.endsWith(".$portalHost")) return true
        return streamHeaders.keys.any { it.equals(target, true) } ||
            storageAuth.keys.any { it.equals(target, true) }
    }

    /**
     * En-têtes d'identité Stalker d'une requête d'image : uniquement sur le
     * portail et les stockages annoncés par `create_link`. L'agent de l'app est
     * ajouté séparément, donc un CDN d'affiches ne reçoit jamais le cookie, le
     * MAC ni le jeton d'une session.
     */
    private fun imageSessionHeaders(host: String?): Map<String, String> {
        if (!trustedPortalHost(host)) return emptyMap()
        val headers = LinkedHashMap(mediaHeaders(host))
        headers.remove("User-Agent")
        return headers
    }

    /** Racine du serveur de la playlist, pour compléter les affiches relatives. */
    fun imageBase(): String? = when (store.sourceMode) {
        Store.MODE_XTREAM -> store.xtreamHost.trim().let {
            when {
                it.isEmpty() -> null
                it.startsWith("http", true) -> it
                else -> "http://$it"
            }
        }
        Store.MODE_STALKER -> runCatching { Stalker.rootOf(store.stalkerUrl) }.getOrNull()
        else -> store.playlistUrl.trim().takeIf { it.startsWith("http", true) }
    }

    /**
     * En-têtes envoyés avec les flux : les portails Stalker refusent une requête
     * sans l'adresse MAC ni le jeton de session (HTTP 401/403 dans le lecteur),
     * et les proxys MAG attendent leur propre User-Agent. Le MAC est envoyé même
     * avant l'ouverture de session, sinon une playlist déjà en cache joue sans
     * cookie et se fait refuser.
     */
    fun mediaHeaders(host: String? = null): Map<String, String> {
        // Le jeu d'en-têtes retenu à la dernière vérification est rechargé avant
        // lecture : au redémarrage, aucune variante n'est rejouée à l'aveugle.
        ensureHostState()
        return mediaHeaders(host, host?.let { mediaMode[it] } ?: 0)
    }

    private fun mediaHeaders(host: String?, mode: Int): Map<String, String> {
        ensureHostState()
        if (store.sourceMode != Store.MODE_STALKER) {
            return mapOf("User-Agent" to M3u.USER_AGENT)
        }
        val session = stalkerSession
        val mac = session?.mac ?: store.effectiveMac
        val root = session?.root ?: Stalker.rootOf(store.stalkerUrl)
        val token = session?.token.orEmpty()
        var cookie = "mac=$mac; stb_lang=fr; timezone=Europe/Paris"
        if (token.isNotBlank()) cookie += "; token=$token"
        val portalHost = runCatching { java.net.URL(store.stalkerUrl).host }.getOrNull()
        val isPortal = host != null && portalHost != null &&
            (host == portalHost || host.endsWith(".$portalHost"))
        // Un stockage (CDN) refuse souvent un jeton Bearer inconnu : par défaut on
        // ne l'envoie qu'au portail. Si la vérification du lien d'épisode montre
        // qu'un hôte l'exige, on le lui envoie ensuite. Le cookie reste toujours là.
        val needsToken = isPortal || (host != null && storageAuth[host] == 1)
        val headers = linkedMapOf<String, String>()
        // Camouflage Anti-DPI (vionix_native AntiBridageShieldManager) : sur les
        // stockages CDN hors portail, utiliser un User-Agent Chrome 124 évite le
        // ciblage DPI/bridage FAI sur « MAG200 ». En cas de refus 401, les modes
        // 1 et 2 retombent automatiquement sur l'agent MAG250 d'origine.
        val useCamouflage = store.antiBridageShield && !isPortal && mode == 0
        headers["User-Agent"] = if (useCamouflage) {
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
        } else {
            Stalker.UA
        }
        headers["Cookie"] = cookie
        if (root.isNotBlank()) headers["Referer"] = root
        if (isPortal) headers["X-User-Agent"] = Stalker.XUA
        if (needsToken && token.isNotBlank()) headers["Authorization"] = "Bearer $token"
        // Un CDN peut refuser le cookie/le jeton du portail : les profils 1 et 2
        // sont les replis testés quand la vérification d'un lien répond 401.
        when {
            mode >= 2 && !isPortal -> {
                headers.clear()
                headers["User-Agent"] = Stalker.UA
            }
            mode >= 1 && !isPortal -> {
                headers["User-Agent"] = Stalker.UA
                headers.remove("Cookie")
                headers.remove("Referer")
                headers.remove("Authorization")
            }
        }
        // Les en-têtes dictés par le portail pour ce stockage priment sur les nôtres.
        if (host != null) streamHeaders[host]?.let { headers.putAll(it) }
        return headers
    }

    /**
     * Retient les en-têtes que le portail attache au lien d'un stockage.
     *
     * Seuls les en-têtes stables sont mémorisés (agent, Referer, X-User-Agent) :
     * un cookie ou un jeton de session rejoué au lancement suivant serait déjà
     * expiré et provoquerait justement le 401 qu'on cherche à éviter.
     */
    private fun rememberStream(link: Stalker.StreamLink) {
        if (link.headers.isEmpty()) return
        ensureHostState()
        val host = runCatching { java.net.URL(link.url).host }.getOrNull() ?: return
        val stable = link.headers.filterKeys {
            val name = it.lowercase(Locale.ROOT)
            name != "authorization" && name != "cookie"
        }
        if (stable.isEmpty()) return
        streamHeaders[host] = stable
        persistStreamHeaders()
    }

    /** Rouvre une session Stalker (jeton expiré, flux refusé en 401/403). */
    suspend fun renewStalkerSession(): Boolean = withContext(Dispatchers.IO) {
        val preferred = stalkerSession?.loadUrl?.ifBlank { null } ?: lastLoadUrl.ifBlank { null }
        stalkerSession = null
        val session = runCatching {
            Stalker.connect(http, store.stalkerUrl, store.effectiveMac, preferred)
        }.getOrNull()
        if (session != null) {
            stalkerSession = session
            lastLoadUrl = session.loadUrl
            return@withContext true
        }
        false
    }

    /** URL réellement lisible d'une chaîne (résolution Stalker `create_link` si besoin). */
    suspend fun streamUrl(channel: Channel): String = withContext(Dispatchers.IO) {
        if (!channel.id.startsWith("stk:")) return@withContext channel.url
        var session = runCatching { ensureStalker() }.getOrNull()
            ?: return@withContext channel.url
        var link = runCatching { Stalker.liveLink(http, session, channel.cmd, channel.tvgId) }
            .getOrNull()
        // Session expirée : le portail renvoie une adresse réservée, on rouvre
        // la session puis on redemande avant de retomber sur l'URL directe.
        if (link == null && store.sourceMode == Store.MODE_STALKER) {
            runCatching { renewStalkerSession() }
            session = runCatching { ensureStalker() }.getOrNull() ?: return@withContext channel.url
            link = runCatching { Stalker.liveLink(http, session, channel.cmd, channel.tvgId) }
                .getOrNull()
        }
        link?.let { rememberStream(it) }
        val resolved = link?.url?.takeIf { it.isNotBlank() }
        if (resolved != null) return@withContext resolved
        // Repli direct quand le portail ne délivre pas de lien signé.
        if (session.root.isNotBlank() && channel.tvgId.isNotBlank()) {
            return@withContext "${session.root}/play/live.php?mac=${session.mac}&stream=${channel.tvgId}&extension=m3u8"
        }
        channel.url
    }

    /** URL réellement lisible d'un film / d'une série Stalker. */
    suspend fun vodUrl(item: VodItem): String = withContext(Dispatchers.IO) {
        // Guide anti-coupure : le soir, sur un hôte historiquement lent,
        // préférer une version HEVC / 720p du même titre (débit divisé par ~2).
        val light = lightEveningAlternative(item)
        // Sinon une fiche 4K joue sa version FHD quand elle existe.
        val chosen = light ?: fhdAlternative(item) ?: item
        if (light != null) {
            Log.i("Repo", "vod: version légère choisie le soir · «${item.name}» -> «${light.name}»")
        } else if (chosen !== item) {
            Log.i("Repo", "vod: version FHD choisie à la place de 4K · «${item.name}»")
        }
        if (store.sourceMode != Store.MODE_STALKER || chosen.cmd.orEmpty().isBlank()) {
            return@withContext chosen.url.orEmpty()
        }
        var session = runCatching { ensureStalker() }.getOrNull()
            ?: return@withContext chosen.url.orEmpty()
        var link = runCatching { Stalker.vodLink(http, session, chosen.cmd.orEmpty()) }.getOrNull()
        // Session expirée : on rouvre la session puis on redemande le lien.
        if (link == null && store.sourceMode == Store.MODE_STALKER) {
            runCatching { renewStalkerSession() }
            session = runCatching { ensureStalker() }.getOrNull() ?: return@withContext chosen.url.orEmpty()
            link = runCatching { Stalker.vodLink(http, session, chosen.cmd.orEmpty()) }.getOrNull()
        }
        link?.let { rememberStream(it) }
        val resolved = link?.url?.takeIf { it.isNotBlank() }
        if (resolved != null) return@withContext resolved
        // Repli direct quand le portail ne délivre pas de lien signé.
        return@withContext "${session.root}/play/movie.php?mac=${session.mac}&stream=${chosen.id}&extension=${chosen.ext.orEmpty().ifBlank { "mp4" }}"
    }

    /**
     * Version FHD du même film quand la fiche choisie est en 4K (guide
     * anti-coupure). Renvoie null si le catalogue n'a pas de version FHD.
     */
    fun fhdAlternative(item: VodItem): VodItem? {
        if (!UHD_MARK.containsMatchIn(item.name)) return null
        val key = titleKey(item.name)
        if (key.isBlank()) return null
        val kind = if (item.kind == VodItem.KIND_SERIES) {
            VodItem.KIND_SERIES
        } else {
            VodItem.KIND_MOVIE
        }
        return store.loadVod(kind).firstOrNull { candidate ->
            candidate.id != item.id &&
                (candidate.url.orEmpty().isNotBlank() || candidate.cmd.orEmpty().isNotBlank()) &&
                FHD_MARK.containsMatchIn(candidate.name) &&
                titleKey(candidate.name) == key &&
                (item.year.orEmpty().isBlank() || candidate.year.orEmpty().isBlank() ||
                    candidate.year == item.year)
        }
    }

    /**
     * Version HEVC / 720p / HD du même film ou de la même série quand, entre
     * 18 h et 00 h, l'hôte du flux est historiquement lent à cette heure.
     * Renvoie null si aucun candidat plus léger n'existe.
     */
    fun lightEveningAlternative(item: VodItem): VodItem? {
        val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        if (hour !in 18..23) return null
        val host = runCatching { java.net.URL(item.url.orEmpty()).host }.getOrNull()
            ?.lowercase(Locale.ROOT).orEmpty()
        if (host.isBlank()) return null
        val profile = CdnHourlyProfile(store.cdnHourlyRaw)
        if (!profile.shouldPreferLightQuality(host, hour)) return null
        val key = titleKey(item.name)
        if (key.isBlank()) return null
        val kind = if (item.kind == VodItem.KIND_SERIES) {
            VodItem.KIND_SERIES
        } else {
            VodItem.KIND_MOVIE
        }
        fun rank(name: String): Int = when {
            UHD_MARK.containsMatchIn(name) -> 4
            FHD_MARK.containsMatchIn(name) -> 3
            HEVC_MARK.containsMatchIn(name) -> 2
            HD_MARK.containsMatchIn(name) -> 2
            else -> 3
        }
        val currentRank = rank(item.name)
        val candidates = store.loadVod(kind).filter { candidate ->
            candidate.id != item.id &&
                (candidate.url.orEmpty().isNotBlank() || candidate.cmd.orEmpty().isNotBlank()) &&
                titleKey(candidate.name) == key &&
                (item.year.orEmpty().isBlank() || candidate.year.orEmpty().isBlank() ||
                    candidate.year == item.year) &&
                rank(candidate.name) < currentRank &&
                (HEVC_MARK.containsMatchIn(candidate.name) || HD_MARK.containsMatchIn(candidate.name))
        }
        if (candidates.isEmpty()) return null
        return candidates.minByOrNull { candidate ->
            val r = rank(candidate.name)
            // HEVC 720p/HD d'abord, puis 720p, puis le reste.
            r * 10 + if (HEVC_MARK.containsMatchIn(candidate.name)) 0 else 1
        }
    }

    /** Marqueurs 4K dans un titre de film. */
    private val UHD_MARK = Regex("(?i)\\b(4K|UHD|2160P?)\\b")
    /** Marqueurs FHD dans un titre de film. */
    private val FHD_MARK = Regex("(?i)\\b(FHD|1080P?)\\b")
    /** Marqueurs HEVC / 720p / HD pour les versions légères. */
    private val HEVC_MARK = Regex("(?i)\\b(HEVC|H\\.?265|X265)\\b")
    private val HD_MARK = Regex("(?i)\\b(720P?|HD|SD|480P?)\\b")

    /** Titre sans marqueur de qualité, pour comparer deux versions du même film. */
    private fun titleKey(name: String): String = name
        .replace(
            Regex(
                "(?i)\\b(4K|UHD|2160P?|FHD|1080P?|1080I|720P?|HD|H265|H264|HEVC|X265|X264)\\b"
            ),
            " "
        )
        .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
        .trim()
        .lowercase(Locale.ROOT)

    /**
     * Lien d'un épisode, joué immédiatement : comme pour un film, un seul
     * `create_link` est demandé et il n'est pas vérifié au préalable.
     */
    suspend fun episodeUrl(episode: VodEpisode): String = withContext(Dispatchers.IO) {
        if (store.sourceMode != Store.MODE_STALKER) return@withContext episode.url
        val session = runCatching { ensureStalker() }.getOrNull()
            ?: return@withContext episode.url.ifBlank { "" }
        episodeUrl(session, episode.cmd, episode.number, episode.url, verify = false)
    }

    /**
     * Lien fraîchement résolu (reprise après un 401, épisode suivant, film).
     * `plain = true` redemande le lien sans le paramètre `series`, pour les
     * middlewares qui refusent ce paramètre sur un épisode.
     */
    suspend fun resolveEpisode(
        cmd: String,
        number: Int,
        verify: Boolean = false,
        plain: Boolean = false
    ): String = withContext(Dispatchers.IO) {
        if (store.sourceMode != Store.MODE_STALKER || cmd.isBlank()) return@withContext ""
        var session = runCatching { ensureStalker() }.getOrNull() ?: return@withContext ""
        var resolved = episodeUrl(session, cmd, number, "", verify, plain)
        // Session expirée : on rouvre la session puis on redemande le lien.
        if (resolved.isBlank() && store.sourceMode == Store.MODE_STALKER) {
            runCatching { renewStalkerSession() }
            session = runCatching { ensureStalker() }.getOrNull() ?: return@withContext ""
            resolved = episodeUrl(session, cmd, number, "", verify, plain)
        }
        resolved
    }

    /**
     * Lien frais d'un **film** (ou d'une série vue comme un film), sans le
     * paramètre `series`. Ce paramètre doit rester vide pour un film : sinon
     * le middleware renvoie un lien que le stockage refuse en 401.
     */
    suspend fun resolveVod(cmd: String): String = withContext(Dispatchers.IO) {
        if (store.sourceMode != Store.MODE_STALKER || cmd.isBlank()) return@withContext ""
        var session = runCatching { ensureStalker() }.getOrNull() ?: return@withContext ""
        var link = runCatching { Stalker.vodLink(http, session, cmd) }.getOrNull()
        // Session expirée : on rouvre la session puis on redemande le lien.
        if (link == null && store.sourceMode == Store.MODE_STALKER) {
            runCatching { renewStalkerSession() }
            session = runCatching { ensureStalker() }.getOrNull() ?: return@withContext ""
            link = runCatching { Stalker.vodLink(http, session, cmd) }.getOrNull()
        }
        link?.let { rememberStream(link) }
        link?.url?.takeIf { it.isNotBlank() } ?: ""
    }

    /**
     * Lien frais d'un film retrouvé par son identifiant, quand la commande `cmd`
     * n'a pas été transmise au lecteur. Évite de jouer sur un lien expiré sans
     * moyen de le renouveler.
     */
    suspend fun resolveVodById(id: String): String = withContext(Dispatchers.IO) {
        if (store.sourceMode != Store.MODE_STALKER || id.isBlank()) return@withContext ""
        var session = runCatching { ensureStalker() }.getOrNull() ?: return@withContext ""
        var cmd = runCatching { Stalker.vodCmd(http, session, id) }.getOrNull().orEmpty()
        var link = if (cmd.isNotBlank()) runCatching { Stalker.vodLink(http, session, cmd) }.getOrNull() else null
        // Session expirée : on rouvre la session puis on redemande.
        if (link == null && store.sourceMode == Store.MODE_STALKER) {
            runCatching { renewStalkerSession() }
            session = runCatching { ensureStalker() }.getOrNull() ?: return@withContext ""
            cmd = runCatching { Stalker.vodCmd(http, session, id) }.getOrNull().orEmpty()
            link = if (cmd.isNotBlank()) runCatching { Stalker.vodLink(http, session, cmd) }.getOrNull() else null
        }
        link?.let { rememberStream(it) }
        val resolved = link?.url?.takeIf { it.isNotBlank() }
        if (resolved != null) return@withContext resolved
        // Repli direct quand le portail ne délivre pas de lien signé.
        if (session.root.isNotBlank()) {
            return@withContext "${session.root}/play/movie.php?mac=${session.mac}&stream=$id&extension=mp4"
        }
        ""
    }

    /**
     * Résolution d'un épisode en **un seul** appel à `create_link` : sur ces
     * middlewares chaque appel renouvelle le jeton signé du stockage, donc demander
     * deux variantes (avec puis sans `series`) invalidait la première et la lecture
     * partait sur un lien mort — d'où le 401 des séries alors que le film, qui ne
     * demande qu'un lien, passait.
     */
    private fun episodeUrl(
        session: Stalker.Session,
        cmd: String,
        number: Int,
        direct: String,
        verify: Boolean,
        plain: Boolean = false
    ): String {
        val link = if (cmd.isNotBlank()) {
            runCatching {
                if (plain) Stalker.vodLink(http, session, cmd)
                else Stalker.episodeLink(http, session, cmd, number)
            }.getOrNull()
        } else {
            null
        }
        link?.let { rememberStream(it) }
        val url = link?.url?.takeIf { it.isNotBlank() }
            ?: direct.takeIf { it.isNotBlank() }
            ?: return ""
        // Une vérification consomme le lien signé : jamais avant la lecture.
        if (verify) probe(url)
        return url
    }

    /**
     * Vérifie qu'un lien de stockage répond vraiment, sans jeton puis avec le jeton
     * du portail. Le mode retenu est mémorisé pour cet hôte : la lecture utilise
     * alors exactement les en-têtes qui ont fonctionné.
     */
    private fun probe(url: String): Boolean {
        ensureHostState()
        val host = runCatching { java.net.URL(url).host }.getOrNull() ?: return false
        val deadline = System.currentTimeMillis() + 12_000L
        val modes = listOf(mediaMode[host] ?: 0, 0, 1, 2).distinct()
        val bearers = listOf(storageAuth[host] == 1, false, true).distinct()
        for (mode in modes) {
            for (bearer in bearers) {
                if (System.currentTimeMillis() >= deadline) return false
                if (probe(url, host, bearer, mode)) {
                    mediaMode[host] = mode
                    storageAuth[host] = if (bearer) 1 else 0
                    persistStorageAuth()
                    persistMediaModes()
                    return true
                }
            }
        }
        return false
    }

    /**
     * Passe au jeu d'en-têtes suivant pour un hôte, après un 401 en lecture :
     * cookie du portail refusé, puis sans jeton, puis requête minimale MAG.
     */
    fun nextMediaMode(host: String?): Int {
        if (host.isNullOrBlank()) return 0
        ensureHostState()
        val mode = ((mediaMode[host] ?: 0) + 1) % 3
        mediaMode[host] = mode
        persistMediaModes()
        return mode
    }

    private fun probe(url: String, host: String, bearer: Boolean, mode: Int): Boolean = runCatching {
        val token = stalkerSession?.token.orEmpty()
        val request = okhttp3.Request.Builder()
            .url(url)
            .apply {
                mediaHeaders(host, mode).forEach { (name, value) -> header(name, value) }
                if (bearer && token.isNotBlank()) header("Authorization", "Bearer $token")
                else removeHeader("Authorization")
            }
            .build()
        probeHttp.newCall(request).execute().use { response ->
            // On ne considère le lien utilisable que s'il répond réellement (2xx/3xx).
            // Un 405 (méthode refusée) ou tout autre 4xx/5xx signale un lien cassé,
            // ce que l'ancien test (« pas 401-403 ») masquait.
            response.code in 200..399
        }
    }.getOrDefault(false)

    /**
     * Identité de la source au moment où un chargement démarre (profil, playlist
     * et empreinte du portail). Les résultats sont rangés dans le cache de cette
     * playlist et jamais dans celui de la source qui aurait remplacé l'ancienne
     * entre-temps : sans cela, un chargement terminé après un changement d'IPTV
     * mélangeait les films, les séries et les chaînes des deux abonnements.
     */
    private fun sourceSnapshot(): String =
        store.activePlaylistId + "|" + store.activeSourceFingerprint()

    /** La source dont le chargement est parti est-elle toujours celle affichée ? */
    private fun sourceUnchanged(snapshot: String): Boolean = snapshot == sourceSnapshot()

    /** Sérialise la lecture du cache : l'accueil et l'écran TV peuvent la demander en même temps. */
    private val cacheLock = Any()

    fun loadFromCache() {
        val playlistId = store.activePlaylistId
        // Le cache relu est celui de l'IPTV active : si la source a changé
        // depuis le dernier chargement, on relit, même si [loaded] est vrai.
        if (loaded && memoryPlaylistId == playlistId && channels.isNotEmpty()) return
        synchronized(cacheLock) {
            // Un autre écran a pu charger les chaînes pendant l'attente du verrou.
            if (loaded && memoryPlaylistId == playlistId && channels.isNotEmpty()) return
            loadFromCacheLocked(playlistId)
        }
    }

    private fun loadFromCacheLocked(playlistId: String) {
        channels = completeChannelImages(store.loadChannels())
        replaceEpg(store.loadEpg())
        memoryPlaylistId = playlistId
        loaded = channels.isNotEmpty()
    }

    /**
     * Force une nouvelle lecture des chaînes sur le disque pour l'IPTV active.
     * Sert quand une lecture concurrente a rendu une liste vide alors que le
     * cache disque, lui, contient les chaînes.
     */
    fun reloadFromDisk() {
        val playlistId = store.activePlaylistId
        synchronized(cacheLock) {
            loadFromCacheLocked(playlistId)
            visibleCache = null
            visibleCacheKey = ""
            homeChannels = emptyList()
            homeChannelsOwner = ""
        }
    }

    /** Résumé lisible de l'état des chaînes (mémoire + cache disque), pour le journal. */
    fun channelsDiagnostics(): String {
        val pid = store.activePlaylistId
        val visible = if (loadedForActivePlaylist()) {
            runCatching { visibleChannels().size }.getOrNull() ?: -1
        } else -1
        val cache = runCatching { store.channelsCacheInfo() }.getOrDefault("cache=?")
        return "iptv=${pid.ifBlank { "-" }} loaded=$loaded owner=${memoryPlaylistId.ifBlank { "-" }} " +
            "même=${memoryPlaylistId == pid} mémoire=${channels.size} visibles=$visible $cache"
    }

    /**
     * Les chaînes et le guide en mémoire appartiennent-ils à l'IPTV active ?
     * Faux dès qu'une autre playlist a été sélectionnée, même si l'écran n'a
     * pas encore rechargé : l'ancienne source ne peut plus être affichée.
     */
    fun loadedForActivePlaylist(): Boolean =
        loaded && memoryPlaylistId == store.activePlaylistId

    private fun ensureStalker(): Stalker.Session {
        stalkerSession?.let { return it }
        val session = Stalker.connect(http, store.stalkerUrl, store.effectiveMac, lastLoadUrl.ifBlank { null })
        stalkerSession = session
        lastLoadUrl = session.loadUrl
        return session
    }

    /** Un seul téléchargement de playlist à la fois (accueil et écran TV au démarrage). */
    private val refreshMutex = Mutex()

    suspend fun refresh(
        includeEpg: Boolean = true,
        onStatus: (String) -> Unit = {}
    ): Result<Int> = withContext(Dispatchers.IO) {
        refreshMutex.withLock {
        try {
            lastError = null
            stalkerSession = null
            onStatus("Téléchargement de la playlist…")

            // Une seule source est interrogée : la playlist active. Aucun repli
            // automatique sur un autre abonnement enregistré : si la mise à jour
            // échoue, l'IPTV choisi reste actif et l'erreur est remontée.
            if (store.playlists.isNotEmpty() && store.activePlaylistId.isBlank()) {
                // Configuration héritée : des abonnements sont enregistrés mais
                // aucun n'est actif. On active le premier, une seule fois.
                store.playlists.firstOrNull()?.let { first ->
                    runCatching { store.activatePlaylist(first.id) }
                }
            }
            stalkerSession = null
            // Chaînes, catalogue et guide sont rangés pour cette playlist précise,
            // même si l'utilisateur change de source pendant le téléchargement.
            val snapshot = sourceSnapshot()
            val playlistId = store.activePlaylistId
            val list = runCatching {
                when (store.sourceMode) {
                    Store.MODE_STALKER -> Stalker.channels(http, ensureStalker()) { count, total ->
                        onStatus(
                            if (total > 0) "Chaînes… $count / $total" else "Chaînes… $count"
                        )
                    }
                    Store.MODE_XTREAM -> Xtream.channels(
                        http,
                        store.xtreamHost,
                        store.xtreamUser,
                        store.xtreamPass
                    )
                    else -> {
                        val url = store.playlistUrl.trim()
                        if (url.isEmpty()) error("Aucune URL de playlist configurée")
                        M3u.parse(M3u.read(appContext, http, url), url)
                    }
                }
            }.getOrThrow()
            if (list.isEmpty()) error("La playlist ne contient aucune chaîne")

            // Les chaînes vont dans le cache de l'IPTV qui les a fournies.
            store.saveChannelsForPlaylist(list, playlistId)
            store.clearVodCache(playlistId)
            // La source a changé en cours de route : ces chaînes ne remplacent
            // pas celles de la source affichée (l'écran rechargera la bonne).
            if (!sourceUnchanged(snapshot)) return@withLock Result.success(list.size)
            channels = list
            memoryPlaylistId = playlistId
            visibleCache = null
            visibleCacheKey = ""
            channelsForCache.clear()
            // Sélection légère pour l'accueil : on la calcule et on la persiste
            // pendant le refresh, pour que l'accueil ne relise jamais les 7068.
            val homeSelection = homeSelectionFrom(list)
            homeChannels = homeSelection
            homeChannelsOwner = playlistId
            runCatching { store.saveHomeChannels(homeSelection, playlistId) }
            store.lastRefresh = System.currentTimeMillis()
            // Le catalogue films/séries n'est vidé qu'une fois la nouvelle liste
            // de chaînes obtenue : une mise à jour en échec ne doit pas effacer
            // les catalogues de la source conservée.

            if (includeEpg) {
                val url = when {
                    store.epgUrl.isNotBlank() -> store.epgUrl.trim()
                    store.sourceMode == Store.MODE_XTREAM ->
                        Xtream.epgUrl(store.xtreamHost, store.xtreamUser, store.xtreamPass)
                    else -> ""
                }
                if (url.isNotBlank()) {
                    onStatus("Téléchargement du guide…")
                    runCatching {
                        val file = store.epgFile(playlistId)
                        M3u.readTo(appContext, http, url, file)
                        onStatus("Analyse du guide…")
                        val result = Xmltv.parse(file)
                        // Guide arrivé après un changement de source : il n'est
                        // ni installé à l'écran ni écrit dans un autre cache.
                        if (!sourceUnchanged(snapshot)) {
                            runCatching { file.delete() }
                            return@withLock Result.success(list.size)
                        }
                        replaceEpg(pruneEpg(result.programs), result.aliases)
                        // Guide rangé sous l'IPTV qui l'a fourni, jamais sous
                        // celle qui aurait été activée entre-temps.
                        store.saveEpgForPlaylist(epg, playlistId)
                    }.onFailure { error ->
                        lastError = "EPG : ${error.message}"
                    }
                }
            }

            // Le guide de secours n'est jamais téléchargé ici : il retarderait
            // l'affichage de l'accueil. Les écrans le demandent en tâche de fond
            // (voir [needsFallbackEpg]).
            loaded = true
            Result.success(list.size)
        } catch (error: Throwable) {
            lastError = error.message ?: "Erreur inconnue"
            Result.failure(error)
        }
        }
    }

    /** Guides publics de secours, essayés dans l'ordre quand le fournisseur n'en donne pas. */
    private val fallbackEpgUrls = listOf(
        "https://epg.lat/files/fr.xml.gz",
        "https://xmltvfr.fr/xmltv/xmltv_tnt.xml.gz",
        "https://iptv-epg.org/files/epg-fr.xml.gz"
    )

    /** Ne garde que les jours utiles et retire les descriptions si l'option est coupée. */
    private fun pruneEpg(parsed: Map<String, List<Program>>): Map<String, List<Program>> {
        val cutoff = System.currentTimeMillis() - store.epgDays.coerceAtLeast(1) * 24 * 60 * 60 * 1000L
        val withDesc = store.epgStoreDesc
        val pruned = HashMap<String, List<Program>>(parsed.size)
        parsed.forEach { (key, programs) ->
            val kept = programs
                .filter { it.stop > cutoff }
                .map { program -> if (withDesc) program else program.copy(desc = "") }
            if (kept.isNotEmpty()) pruned[key] = kept
        }
        return pruned
    }

    /**
     * true dès qu'une chaîne visible n'a aucun programme : un guide public
     * complète alors les trous. Un EPG fournisseur qui marche en partie n'est
     * jamais remplacé (voir [loadInternetEpg]).
     */
    fun needsFallbackEpg(): Boolean {
        val list = visibleChannels().ifEmpty { channels }
        if (list.isEmpty()) return false
        return list.take(300).any { programsFor(it).isEmpty() }
    }

    /**
     * Guide de secours : quand l'EPG du fournisseur est vide ou trop incomplet,
     * les programmes manquants sont repris d'un guide public francophone. Les
     * programmes déjà fournis sont conservés tels quels.
     * Renvoie true si le guide a été complété.
     */
    suspend fun loadInternetEpg(force: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        if (!force && !needsFallbackEpg()) return@withContext false
        val now = System.currentTimeMillis()
        if (!force && now - store.lastFallbackEpg < 12 * 60 * 60 * 1000L) return@withContext false
        store.lastFallbackEpg = now
        val snapshot = sourceSnapshot()
        val playlistId = store.activePlaylistId
        val file = java.io.File(appContext.cacheDir, "epg_fallback.xml")
        for (url in fallbackEpgUrls) {
            val result = runCatching {
                M3u.readTo(appContext, http, url, file)
                Xmltv.parse(file)
            }.getOrNull() ?: continue
            val pruned = pruneEpg(result.programs)
            if (pruned.isEmpty()) continue
            // Le guide du fournisseur prime : le guide public ne remplit que les
            // chaînes restées sans programme, et prolonge celles dont le
            // fournisseur s'arrête plus tôt (aucun programme n'est remplacé).
            val supplier = epg
            val merged = LinkedHashMap(supplier)
            pruned.forEach { (key, programs) ->
                val existing = supplier[key]
                if (existing == null) {
                    // Chaîne sans guide : la clé publique est ajoutée telle quelle.
                    val covered = supplier.containsKey(key.lowercase(Locale.ROOT))
                    if (!covered) merged[key] = programs
                } else {
                    val lastStop = existing.lastOrNull()?.stop ?: 0L
                    val extra = programs.filter { it.start >= lastStop }
                    if (extra.isNotEmpty()) {
                        // Déduplication : éviter les doublons (même titre + même créneau ± 5 min).
                        val deduped = extra.filter { newProg ->
                            existing.none { oldProg ->
                                oldProg.title == newProg.title &&
                                    Math.abs(oldProg.start - newProg.start) < 5 * 60_000L
                            }
                        }
                        if (deduped.isNotEmpty()) merged[key] = existing + deduped
                    }
                }
            }
            if (!sourceUnchanged(snapshot)) {
                runCatching { file.delete() }
                return@withContext false
            }
            replaceEpg(merged, result.aliases)
            store.saveEpgForPlaylist(merged, playlistId)
            runCatching { file.delete() }
            return@withContext true
        }
        runCatching { file.delete() }
        false
    }

    /** Changement de profil : tout ce qui était chargé en mémoire est oublié. */
    fun resetForProfile() {
        // Nouveau profil : ses listes (favoris, noms, catégories masquées)
        // passent sous son IPTV active avant tout affichage.
        runCatching { store.migrateScopedContent() }
        channels = emptyList()
        memoryPlaylistId = ""
        homeChannels = emptyList()
        homeChannelsOwner = ""
        channelsForCache.clear()
        replaceEpg(emptyMap())
        loaded = false
        lastError = null
        stalkerSession = null
        mediaMode.clear()
        storageAuth.clear()
        streamHeaders.clear()
        // La prochaine requête recharge les en-têtes persistés du nouveau profil.
        hostStateOwner = ""
    }

    /** Complète le guide des chaînes Stalker (short EPG), par lots. */
    suspend fun loadStalkerEpg(targets: List<Channel>, limit: Int = 40) = withContext(Dispatchers.IO) {
        if (store.sourceMode != Store.MODE_STALKER) return@withContext
        val snapshot = sourceSnapshot()
        val playlistId = store.activePlaylistId
        val session = runCatching { ensureStalker() }.getOrNull() ?: return@withContext
        val map = HashMap(epg)
        var count = 0
        for (channel in targets) {
            if (count >= limit) break
            if (map.containsKey(channel.id)) continue
            val programs = runCatching { Stalker.epg(http, session, channel.tvgId, 8) }
                .getOrDefault(emptyList())
            if (programs.isNotEmpty()) {
                map[channel.id] = programs
                count++
            }
        }
        // Source changée pendant la lecture du guide court : ces programmes
        // appartiennent à l'ancienne IPTV et ne sont ni affichés ni enregistrés.
        if (!sourceUnchanged(snapshot)) return@withContext
        if (count > 0) {
            replaceEpg(map)
            store.saveEpgForPlaylist(map, playlistId)
        }
    }

    suspend fun loadVod(
        kind: String,
        force: Boolean = false,
        onStatus: (String) -> Unit = {}
    ): List<VodItem> = withContext(Dispatchers.IO) {
        val snapshot = sourceSnapshot()
        val playlistId = store.activePlaylistId
        if (!force) {
            val cached = store.loadVod(kind)
            if (cached.isNotEmpty()) return@withContext visibleVod(tagSource(cached, playlistId))
        }
        onStatus("Chargement du catalogue…")
        val list = runCatching {
            when (store.sourceMode) {
                Store.MODE_XTREAM -> if (kind == VodItem.KIND_SERIES) {
                    Xtream.series(http, store.xtreamHost, store.xtreamUser, store.xtreamPass)
                } else {
                    Xtream.vod(http, store.xtreamHost, store.xtreamUser, store.xtreamPass)
                }
                Store.MODE_STALKER -> Stalker.vod(http, ensureStalker(), kind)
                else -> vodFromChannels(kind)
            }
        }.getOrElse { error ->
            lastError = error.message
            emptyList()
        }
        // Résultat arrivé après un changement de source : jamais affiché ni
        // enregistré, il ne décrit plus l'IPTV sélectionnée.
        if (!sourceUnchanged(snapshot)) return@withContext emptyList()
        val tagged = tagSource(list, playlistId)
        if (tagged.isNotEmpty()) store.saveVodForPlaylist(kind, tagged, playlistId)
        visibleVod(tagged)
    }

    /** Catégories VOD (Stalker) ou catalogue unique pour les autres sources. */
    suspend fun vodCategories(
        kind: String,
        onStatus: (String) -> Unit = {}
    ): List<VodCategory> = withContext(Dispatchers.IO) {
        val snapshot = sourceSnapshot()
        val list = when (store.sourceMode) {
            Store.MODE_STALKER -> {
                onStatus("Chargement des catégories…")
                runCatching { Stalker.vodCategories(http, ensureStalker(), kind) }
                    .getOrElse { error ->
                        lastError = error.message
                        emptyList()
                    }
            }
            else -> listOf(VodCategory("*", "Tout le catalogue"))
        }
        if (!sourceUnchanged(snapshot)) return@withContext emptyList()
        val visible = if (store.hideAdult) list.filterNot { Adult.matches(it.name) } else list
        CategoryOrder.sort(visible) { it.name }
    }

    /** Nombre de titres par catégorie, sans télécharger toutes les pages. */
    suspend fun vodCategoryCounts(
        kind: String,
        ids: List<String>,
        onProgress: (Int, Int) -> Unit = { _, _ -> }
    ): Map<String, Int> = withContext(Dispatchers.IO) {
        if (store.sourceMode != Store.MODE_STALKER || ids.isEmpty()) {
            return@withContext emptyMap()
        }
        val session = runCatching { ensureStalker() }.getOrNull()
            ?: return@withContext emptyMap()
        runCatching {
            Stalker.vodCategoryCounts(http, session, kind, ids, onProgress)
        }.getOrDefault(emptyMap())
    }

    /**
     * Charge une catégorie entière à la demande, puis la garde en cache disque.
     * Les sources non Stalker conservent le chargement complet habituel.
     */
    suspend fun loadVodCategory(
        kind: String,
        genreId: String,
        name: String = "",
        onPartial: (List<VodItem>) -> Unit = {},
        onStatus: (String) -> Unit = {}
    ): List<VodItem> = withContext(Dispatchers.IO) {
        if (store.sourceMode != Store.MODE_STALKER) {
            return@withContext loadVod(kind, onStatus = onStatus)
        }
        val snapshot = sourceSnapshot()
        val playlistId = store.activePlaylistId
        if (genreId != "*") {
            // Une catégorie déjà en cache s'ouvre tout de suite, sans repaginer.
            // Mais on vérifie d'abord qu'elle est complète : si le nombre de
            // titres en cache est inférieur au `total_items` annoncé par le
            // portail, le cache est tronqué (ancienne version ou pagination
            // interrompue) et on retélécharge au lieu de resservir une liste
            // incomplète.
            val cached = store.loadVodCategory(kind, genreId)
            if (cached.isNotEmpty() && store.loadVodCategoryComplete(kind, genreId, playlistId)) {
                return@withContext visibleVod(tagSource(cached, playlistId))
            }
        }
        val session = runCatching { ensureStalker() }.getOrNull()
            ?: return@withContext emptyList()
        val label = if (kind == VodItem.KIND_SERIES) "Séries" else "Films"
        var complete = false
        var list = emptyList<VodItem>()
        var attempt = 0
        while (true) {
            attempt++
            complete = true
            val fetched = runCatching {
                if (genreId == "*") {
                    Stalker.vod(http, session, kind) { done, total ->
                        onStatus(
                            if (total > 0) "Catégories… $done / $total" else "Catégories… $done"
                        )
                    }
                } else {
                    Stalker.vodCategory(
                        http,
                        session,
                        kind,
                        genreId,
                        name,
                        onProgress = { loaded, total ->
                            onStatus(if (total > 0) "$label… $loaded / $total" else "$label… $loaded")
                        },
                        onFirstPage = onPartial,
                        onCoverage = { complete = it },
                        onTotal = { total ->
                            if (total > 0) store.saveVodCategoryTotal(kind, genreId, total, playlistId)
                        }
                    )
                }
            }.getOrElse { error ->
                lastError = error.message
                emptyList()
            }
            if (fetched.isNotEmpty()) list = fetched
            // On retente une fois si la pagination n'est pas allée au bout, pour
            // ne pas laisser une catégorie tronquée (et non mise en cache).
            if (complete || fetched.isEmpty() || attempt >= 2 || genreId == "*") break
        }
        // Une pagination interrompue n'est jamais écrite dans le cache : sa liste
        // partielle serait ensuite servie comme une catégorie entière. Le cache
        // n'est donc rempli qu'une fois la lecture allée au bout.
        if (!sourceUnchanged(snapshot)) return@withContext emptyList()
        val tagged = tagSource(list, playlistId)
        if (tagged.isNotEmpty() && complete) {
            if (genreId == "*") store.saveVodForPlaylist(kind, tagged, playlistId)
            else store.saveVodCategoryForPlaylist(kind, genreId, tagged, playlistId)
            if (genreId != "*") store.saveVodCategoryComplete(kind, genreId, true, playlistId)
        }
        visibleVod(tagged)
    }

    /**
     * Aperçu du catalogue pour l'accueil : cache complet s'il existe, sinon la
     * première page triée par ajout récent (une seule requête pour Stalker).
     */
    suspend fun vodPreview(kind: String, limit: Int = 20): List<VodItem> =
        withContext(Dispatchers.IO) {
            val playlistId = store.activePlaylistId
            val cachedFull = store.loadVod(kind)
            if (cachedFull.isNotEmpty()) return@withContext visibleVod(tagSource(cachedFull)).take(limit)
            val cachedCats = store.loadCachedVodCategories(kind, playlistId)
            if (cachedCats.isNotEmpty()) return@withContext visibleVod(tagSource(cachedCats)).take(limit)
            val snapshot = sourceSnapshot()
            if (store.sourceMode == Store.MODE_STALKER) {
                val session = runCatching { ensureStalker() }.getOrNull()
                    ?: return@withContext emptyList()
                val preview = runCatching {
                    Stalker.vodPreview(http, session, kind, limit)
                }.getOrDefault(emptyList())
                if (!sourceUnchanged(snapshot)) return@withContext emptyList()
                if (preview.isNotEmpty()) {
                    runCatching {
                        store.saveVodCategoryForPlaylist(kind, "home_preview", preview, playlistId)
                    }
                }
                return@withContext visibleVod(tagSource(preview))
            }
            loadVod(kind).take(limit)
        }

    suspend fun vodDetails(item: VodItem): VodDetails = withContext(Dispatchers.IO) {
        runCatching {
            when (store.sourceMode) {
                Store.MODE_XTREAM -> if (item.kind == VodItem.KIND_SERIES) {
                    Xtream.seriesInfo(
                        http,
                        store.xtreamHost,
                        store.xtreamUser,
                        store.xtreamPass,
                        item.id
                    )
                } else {
                    Xtream.vodInfo(
                        http,
                        store.xtreamHost,
                        store.xtreamUser,
                        store.xtreamPass,
                        item.id
                    )
                }
                Store.MODE_STALKER -> {
                    val session = ensureStalker()
                    val found = Stalker.vodDetails(
                        http, session, item.id, item.kind.orEmpty(), item.name.orEmpty()
                    )
                        ?: fallbackDetails(item)
                    // Fiche refusée par le portail : on garde l'affiche de la liste.
                    val info = if (found.backdrop.isBlank()) {
                        found.copy(backdrop = item.poster.orEmpty())
                    } else {
                        found
                    }
                    val link = runCatching { Stalker.vodLink(http, session, item.cmd.orEmpty()) }
                        .getOrNull()
                    link?.let { rememberStream(it) }
                    if (link == null || link.url.isBlank()) info else info.copy(url = link.url)
                }
                else -> fallbackDetails(item)
            }
        }.getOrElse { fallbackDetails(item) }
            .let { details ->
                if (details.plot.isNotBlank()) {
                    store.setVodPlot(item.id, details.plot)
                    details
                } else {
                    // Le portail n'envoie aucun résumé : TMDB d'abord (via le
                    // worker, clé côté serveur), puis IMDb, puis Wikipédia.
                    val year = Regex("(?:19|20)\\d{2}")
                        .find(item.year.orEmpty())
                        ?.value
                        ?.toIntOrNull()
                        ?: 0
                    val isSeries = item.kind == VodItem.KIND_SERIES ||
                        (item.category.orEmpty().lowercase().contains("série") ||
                            item.category.orEmpty().lowercase().contains("series"))
                    val remote = runCatching {
                        Synopsis.fetchRemote(http, item.name.orEmpty(), year, isSeries)
                    }.getOrNull()
                    if (remote != null && remote.hasPlot) {
                        store.setVodPlot(item.id, remote.plot, remote.source)
                        // Compléter seulement ce qui manque : ne pas écraser les
                        // bonnes données du portail.
                        details.copy(
                            plot = remote.plot,
                            plotSource = remote.source,
                            genre = details.genre.ifBlank { remote.genres.joinToString(", ") },
                            released = details.released.ifBlank { if (remote.year > 0) remote.year.toString() else "" },
                            duration = details.duration.ifBlank { remote.duration },
                            rating = details.rating.ifBlank { remote.rating },
                            backdrop = details.backdrop.ifBlank { remote.backdrop },
                            cast = details.cast.ifBlank { remote.cast.joinToString(", ") },
                            director = details.director.ifBlank { remote.director }
                        )
                    } else {
                        val found = runCatching {
                            Synopsis.resolve(http, item.name.orEmpty(), year)
                        }.getOrDefault(Synopsis.Text())
                        if (found.text.isBlank()) details
                        else {
                            // Description gardée sur l'appareil, avec son origine :
                            // le bandeau et la fiche la montrent encore quand le
                            // réseau est coupé, et disent d'où vient le texte.
                            store.setVodPlot(item.id, found.text, found.label)
                            details.copy(plot = found.text, plotSource = found.label)
                        }
                    }
                }
            }
    }

    /** Affiches retrouvées depuis la fiche d'un titre (id → adresse). */
    private val posterCache = java.util.concurrent.ConcurrentHashMap<String, String>()
    /** Adresse déjà attribuée à un autre titre : ce n'est pas une affiche. */
    private val posterOwners = java.util.concurrent.ConcurrentHashMap<String, String>()
    /** Titres dont l'affiche est en cours de recherche. */
    private val posterPending = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * Affiche d'un titre absent de la liste (le portail n'en a pas donné). La
     * fiche du film est interrogée une fois par titre, puis le résultat est
     * gardé en mémoire. Une adresse déjà utilisée pour un autre titre est
     * refusée : c'est la vignette générique du portail, pas une affiche.
     */
    suspend fun posterFor(item: VodItem): String = withContext(Dispatchers.IO) {
        val known = item.poster.orEmpty()
        // Une capture 16:9 du portail n'est pas l'affiche : on demande la fiche.
        if (known.isNotBlank() && !Stalker.isScreenshot(known)) return@withContext known
        val key = "${item.kind}:${item.id}"
        posterCache[key]?.let { return@withContext it }
        if (!posterPending.add(key)) return@withContext ""
        try {
            val found = runCatching {
                when (store.sourceMode) {
                    Store.MODE_STALKER -> {
                        val session = ensureStalker()
                        Stalker.vodDetails(
                            http, session, item.id, item.kind.orEmpty(), item.name.orEmpty()
                        )?.backdrop.orEmpty()
                    }
                    else -> ""
                }
            }.getOrDefault("")
            if (found.isBlank()) return@withContext ""
            val owner = posterOwners.putIfAbsent(found, key)
            if (owner != null && owner != key) return@withContext ""
            posterCache[key] = found
            found
        } finally {
            posterPending.remove(key)
        }
    }

    /**
     * Sans fiche du portail : aucune description inventée, seulement les
     * métadonnées — plus la dernière description reçue pour ce titre, gardée
     * sur l'appareil, pour que la fiche reste lisible hors ligne.
     */
    private fun fallbackDetails(item: VodItem) = VodDetails(
        plot = store.vodPlot(item.id),
        plotSource = store.vodPlotSource(item.id),
        genre = item.category.orEmpty(),
        released = item.year.orEmpty(),
        rating = item.rating.orEmpty(),
        backdrop = item.poster.orEmpty(),
        url = item.url.orEmpty()
    )

    private fun vodFromChannels(kind: String): List<VodItem> {
        val words = if (kind == VodItem.KIND_SERIES) {
            listOf("serie", "série", "series", "saison", "novela")
        } else {
            listOf("vod", "film", "movie", "cinema", "cinéma", "video club")
        }
        return visibleChannels().filter { channel ->
            val group = channel.group.lowercase(Locale.ROOT)
            val name = channel.name.lowercase(Locale.ROOT)
            words.any { group.contains(it) || name.contains(it) }
        }.map { channel ->
            VodItem(
                id = channel.id,
                name = channel.name,
                poster = channel.logo,
                category = channel.group,
                kind = kind,
                url = channel.url,
                ext = "ts"
            )
        }
    }

    /**
     * Catalogue en cache, déjà filtré, pour un premier rendu sans attendre le réseau.
     *
     * La liste est gardée en mémoire après la première lecture : relire et
     * analyser le fichier JSON du catalogue à chaque ouverture de l'accueil
     * coûtait plusieurs secondes sur un gros abonnement. L'entrée est validée
     * par l'empreinte du fichier (taille et date), donc un nouveau catalogue
     * la remplace tout seul.
     */
    fun cachedVod(kind: String): List<VodItem> {
        val key = sourceSnapshot() + "|" + store.vodCacheStamp(kind)
        synchronized(vodMemoryLock) { vodMemory[key]?.let { return it } }
        val full = store.loadVod(kind)
        val raw = if (full.isNotEmpty()) full else store.loadCachedVodCategories(kind, store.activePlaylistId)
        val loaded = visibleVod(tagSource(raw))
        // Un très gros catalogue n'est pas gardé : la mémoire de la box est limitée.
        if (loaded.isNotEmpty() && loaded.size <= VOD_MEMORY_MAX) {
            synchronized(vodMemoryLock) {
                if (vodMemory.size >= 2) vodMemory.clear()
                vodMemory[key] = loaded
            }
        }
        return loaded
    }

    /** Vrai si le catalogue de ce type est déjà en mémoire (aucune lecture disque). */
    fun hasVodInMemory(kind: String): Boolean = synchronized(vodMemoryLock) {
        vodMemory.containsKey(sourceSnapshot() + "|" + store.vodCacheStamp(kind))
    }

    /** Catalogue gardé en mémoire, par type (films, séries) et par empreinte. */
    private val vodMemory = HashMap<String, List<VodItem>>()
    private val vodMemoryLock = Any()

    private companion object {
        /** Au-delà, le catalogue n'est pas gardé en mémoire. */
        const val VOD_MEMORY_MAX = 40_000
    }

    /**
     * Classement « Top 100 du moment »
     * Classement « Top 100 du moment » publié par AlloCiné pour ce type de
     * catalogue. Il est gardé six heures : l'accueil ne relance pas de requête
     * à chaque republication, et le rail survit à une coupure réseau.
     */
    suspend fun topChart(kind: String, force: Boolean = false): List<String> =
        withContext(Dispatchers.IO) {
            val cached = store.readTopChart(kind)
            if (!force && cached.isNotEmpty() &&
                System.currentTimeMillis() - store.topChartAt(kind) < Charts.TTL_MS
            ) {
                return@withContext cached
            }
            val fetched = runCatching { Charts.fetch(http, kind) }.getOrDefault(emptyList())
            if (fetched.isNotEmpty()) store.writeTopChart(kind, fetched)
            if (fetched.isNotEmpty()) fetched else store.readTopChart(kind)
        }

    /**
     * Classement TMDB du moment (top films ou top séries), via le worker. Les
     * titres sont dans l'ordre de popularité TMDB. Renvoie une liste vide si
     * le worker ne répond pas ou n'a pas de clé : l'accueil retombe alors sur
     * le classement local.
     */
    suspend fun tmdbTrending(kind: String): List<Charts.ChartEntry> =
        withContext(Dispatchers.IO) {
            runCatching { Synopsis.fetchTrending(http, kind) }.getOrDefault(emptyList())
        }

    /**
     * Films ou séries récents et populaires (TMDB discover via le worker).
     * Sert de second classement « du moment » quand les tendances de la
     * semaine ne suffisent pas.
     */
    suspend fun tmdbDiscover(
        kind: String,
        year: Int = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)
    ): List<Charts.ChartEntry> =
        withContext(Dispatchers.IO) {
            runCatching { Synopsis.fetchDiscover(http, kind, year = year) }
                .getOrDefault(emptyList())
        }

    /**
     * Classement IMDb du moment avec cache six heures, comme [topChart].
     */
    suspend fun imdbMoviemeterCached(kind: String, force: Boolean = false): List<String> =
        withContext(Dispatchers.IO) {
            val cached = store.readMoviemeter(kind)
            if (!force && cached.isNotEmpty() &&
                System.currentTimeMillis() - store.moviemeterAt(kind) < Charts.TTL_MS
            ) {
                return@withContext cached
            }
            val fetched = runCatching { Synopsis.fetchMoviemeter(http, kind) }.getOrDefault(emptyList())
            if (fetched.isNotEmpty()) store.writeMoviemeter(kind, fetched)
            if (fetched.isNotEmpty()) fetched else store.readMoviemeter(kind)
        }

    /**
     * Films d'une catégorie pour le rail de l'accueil. Stalker charge la seule
     * catégorie demandée (mise en cache disque) ; les autres sources filtrent le
     * catalogue déjà chargé.
     */
    suspend fun moviesOfCategory(category: VodCategory): List<VodItem> =
        withContext(Dispatchers.IO) {
            // Priorité au cache : affichage instantané si les films sont déjà là.
            val cached = store.loadVod(VodItem.KIND_MOVIE).filter {
                it.kind == VodItem.KIND_MOVIE &&
                    (it.category.orEmpty().equals(category.name, true) ||
                        it.category.orEmpty().equals(category.id, true))
            }
            if (cached.isNotEmpty()) return@withContext visibleVod(tagSource(cached))
            if (store.sourceMode == Store.MODE_STALKER) {
                return@withContext loadVodCategory(
                    VodItem.KIND_MOVIE,
                    category.id,
                    category.name
                )
            }
            val all = loadVod(VodItem.KIND_MOVIE)
            // « Tout le catalogue » n'a pas de genre à filtrer ; une vraie
            // catégorie vide ne doit pas afficher tout le catalogue sous son nom.
            if (category.id == "*") return@withContext visibleVod(all)
            val scoped = all.filter {
                it.category.orEmpty().equals(category.name, true) ||
                    it.category.orEmpty().equals(category.id, true)
            }
            visibleVod(scoped)
        }

    /**
     * Liste des chaînes visibles (masque les adultes et les chaînes masquées).
     *
     * Le résultat est mémorisé : un rafraîchissement de l'onglet TV appelle
     * cette fonction plusieurs fois, et chaque appel reparcourait toutes les
     * chaînes (plusieurs milliers sur un gros portail). L'empreinte change dès
     * que la playlist, les chaînes masquées ou le filtre adulte changent.
     */
    /** Expose la liste brute des chaînes (pour la recherche, sans cache). */
    fun allChannelsRaw(): List<Channel> =
        if (loadedForActivePlaylist() && channels.isNotEmpty()) channels else store.loadChannels()

    fun visibleChannels(): List<Channel> {
        // Jamais les chaînes d'une autre IPTV : tant que la source active n'est
        // pas chargée, la liste est vide plutôt que celle de l'ancien abonnement.
        if (!loadedForActivePlaylist()) return emptyList()
        val hidden = store.hiddenChannels
        val hideAdult = store.hideAdult
        val key = "${System.identityHashCode(channels)}|${channels.size}|" +
            "${hidden.hashCode()}|$hideAdult"
        visibleCache?.let { if (key == visibleCacheKey) return it }
        val result = channels.filterNot { channel ->
            hidden.contains(channel.id) ||
                (hideAdult && Adult.matches(channel.name, channel.group))
        }
        visibleCache = result
        visibleCacheKey = key
        return result
    }

    /**
     * Chaînes utiles à l'accueil uniquement (françaises en direct + sport),
     * lues depuis un cache léger plutôt que depuis la liste complète des 7068
     * chaînes. Évite le chargement et le parsing de la playlist complète sur
     * l'écran d'accueil. Retombe sur le filtrage de la liste complète une seule
     * fois si le cache léger n'existe pas encore.
     */
    /**
     * Sélection de chaînes de l'accueil : françaises en direct, sport, puis
     * repli sur les premières chaînes affichables, puis sur les premières
     * chaînes tout court. Jamais vide dès que la playlist contient une chaîne.
     */
    private fun homeSelectionFrom(list: List<Channel>): List<Channel> {
        if (list.isEmpty()) return emptyList()
        val picked = runCatching {
            (HomeRailBuilder.frenchLiveChannels(list).take(25) +
                HomeRailBuilder.sportChannels(list)).distinctBy { it.id }
        }.getOrDefault(emptyList())
        return picked
            .ifEmpty {
                runCatching {
                    list.filter { HomeRailBuilder.isDisplayableChannel(it) }.take(30)
                }.getOrDefault(emptyList())
            }
            .ifEmpty { list.take(30) }
            .filter { it.id.isNotBlank() && it.name.isNotBlank() }
            .ifEmpty { list.filter { it.id.isNotBlank() && it.name.isNotBlank() }.take(30) }
    }

    fun homeChannels(): List<Channel> {
        val playlistId = store.activePlaylistId
        if (homeChannels.isNotEmpty() && homeChannelsOwner == playlistId) return homeChannels
        // La liste complète en mémoire est la seule source fiable : le petit
        // cache d'accueil peut être ancien, incomplet ou d'une autre version.
        // On la charge depuis le disque si besoin, puis on la filtre (léger).
        if (!loadedForActivePlaylist() || channels.isEmpty()) {
            runCatching { loadFromCache() }
        }
        val filtered = runCatching { homeSelectionFrom(channels) }.getOrDefault(emptyList())
        if (filtered.isNotEmpty()) {
            homeChannels = filtered
            homeChannelsOwner = playlistId
            runCatching { store.saveHomeChannels(filtered, playlistId) }
            return filtered
        }
        // Liste complète indisponible : repli sur la sélection légère du disque.
        val cached = runCatching {
            if (playlistId.isBlank()) store.loadHomeChannels()
            else store.loadHomeChannelsForPlaylist(playlistId)
        }.getOrDefault(emptyList())
        if (cached.isNotEmpty()) {
            homeChannels = cached
            homeChannelsOwner = playlistId
            return cached
        }
        return emptyList()
    }

    /** Filtre des contenus adultes, à la demande des réglages. */
    private fun visibleVod(list: List<VodItem>): List<VodItem> {
        val fixed = completeVodImages(list)
        return if (!store.hideAdult) fixed
        else fixed.filterNot { Adult.matches(it.name.orEmpty(), it.category.orEmpty()) }
    }

    /**
     * Complète les logos de chaînes. Les listes fraîchement téléchargées le
     * sont déjà ; cette passe répare aussi les caches écrits avant 2.10.8.
     */
    private fun completeChannelImages(list: List<Channel>): List<Channel> {
        val base = imageBase() ?: return list
        if (list.none { it.logo.isNotBlank() && !it.logo.startsWith("http", true) }) return list
        return list.map { it.copy(logo = ImageUrls.absolute(it.logo, base)) }
    }

    /** Même réparation pour les affiches du catalogue. */
    private fun completeVodImages(list: List<VodItem>): List<VodItem> {
        val base = imageBase() ?: return list
        if (list.none { it.poster.orEmpty().isNotBlank() && !it.poster.orEmpty().startsWith("http", true) }) return list
        return list.map { it.copy(poster = ImageUrls.absolute(it.poster.orEmpty(), base)) }
    }

    fun groups(visible: List<Channel> = visibleChannels()): List<GroupItem> {
        val output = ArrayList<GroupItem>()
        if (store.favorites.isNotEmpty()) {
            output.add(GroupItem("fav", "★ Favoris", GroupItem.Kind.FAVORITES))
        }
        if (store.recents.isNotEmpty()) {
            output.add(GroupItem("recents", "Récents", GroupItem.Kind.RECENTS))
        }
        if (store.myList.isNotEmpty()) {
            output.add(GroupItem("mylist", "Ma liste", GroupItem.Kind.FAVORITES))
        }
        output.add(GroupItem("all", "Toutes les chaînes", GroupItem.Kind.ALL))

        val counts = LinkedHashMap<String, Int>()
        visible.forEach { channel ->
            counts[channel.group] = (counts[channel.group] ?: 0) + 1
        }
        val prefs = store.groupPrefs
        counts.entries
            .filterNot { prefs[it.key]?.hidden == true }
            .sortedWith(
                compareBy({ CategoryOrder.rank(it.key) }, { it.key.lowercase(Locale.ROOT) })
            )
            .forEach { entry ->
                val custom = prefs[entry.key]?.name.orEmpty()
                val label = custom.ifBlank { entry.key }
                output.add(
                    GroupItem(
                        key = "g:${entry.key}",
                        title = label,
                        kind = GroupItem.Kind.GROUP,
                        count = entry.value
                    )
                )
            }
        // Nombre de chaînes par entrée rapide : la colonne des catégories
        // l'affiche directement, sans reparcourir la playlist.
        return output.map { item ->
            when (item.key) {
                "fav" -> item.copy(count = visible.count { store.favorites.contains(it.id) })
                "mylist" -> item.copy(count = store.myList.size)
                "recents" -> item.copy(count = store.recents.size)
                "all" -> item.copy(count = visible.size)
                else -> item
            }
        }
    }

    private fun sortChannels(list: List<Channel>, mode: String): List<Channel> = when (mode) {
        GroupPref.SORT_NAME -> list.sortedBy { it.name.lowercase(Locale.ROOT) }
        GroupPref.SORT_WATCH -> {
            val times = store.watchTime
            list.sortedByDescending { times[it.id] ?: 0L }
        }
        else -> list.sortedBy { it.number }
    }

    /** Catégorie déjà filtrée et triée, avec l'empreinte des données qui la composent. */
    private class ChannelsCacheEntry(val stamp: String, val list: List<Channel>)

    private val channelsForCache =
        java.util.concurrent.ConcurrentHashMap<String, ChannelsCacheEntry>()

    private fun channelsStamp(key: String, visible: List<Channel>): String {
        val name = if (key.startsWith("g:")) key.removePrefix("g:") else key
        val pref = store.groupPref(name)
        return "${System.identityHashCode(visible)}|${visible.size}|" +
            "${store.favorites.hashCode()}|${store.myList.hashCode()}|" +
            "${store.recents.hashCode()}|${store.watchTime.hashCode()}|" +
            "${Store.cacheGeneration()}|${pref.sort}|${pref.favoritesOnly}"
    }

    /**
     * Chaînes d'une catégorie. [visible] permet au guide de calculer une seule
     * fois la liste complète : la recalculer par catégorie figeait l'écran sur
     * les portails à plusieurs milliers de chaînes.
     *
     * Le résultat est mémorisé tant que la playlist, les favoris et l'ordre de
     * la catégorie ne changent pas : revenir sur un bouquet déjà ouvert ne
     * refiltre plus toute la playlist (le clic reste instantané).
     */
    fun channelsFor(key: String, visible: List<Channel> = visibleChannels()): List<Channel> {
        val stamp = channelsStamp(key, visible)
        channelsForCache[key]?.let { if (it.stamp == stamp) return it.list }
        val list = computeChannelsFor(key, visible)
        channelsForCache[key] = ChannelsCacheEntry(stamp, list)
        return list
    }

    private fun computeChannelsFor(key: String, visible: List<Channel>): List<Channel> =
        when {
            key == "fav" -> visible.filter { store.favorites.contains(it.id) }
                .sortedBy { it.name.lowercase(Locale.ROOT) }
            key == "mylist" -> {
                val byId = visible.associateBy { it.id }
                store.myList.mapNotNull { byId[it] }
            }
            key == "recents" -> {
                val byId = visible.associateBy { it.id }
                store.recents.mapNotNull { byId[it] }
            }
            key == "all" -> sortChannels(visible, store.groupPref("all").sort)
            key.startsWith("g:") -> {
                val name = key.removePrefix("g:")
                val pref = store.groupPref(name)
                var list = visible.filter { it.group == name }
                if (pref.favoritesOnly) list = list.filter { store.favorites.contains(it.id) }
                sortChannels(list, pref.sort)
            }
            else -> visible
        }

    fun searchAll(query: String): List<Channel> {
        val needle = normalizeName(query)
        if (needle.isEmpty()) return emptyList()
        return visibleChannels().filter { channel ->
            normalizeName(channel.name).contains(needle) ||
                normalizeName(channel.group).contains(needle)
        }
    }

    fun catchupChannels(): List<Channel> = visibleChannels().filter { Catchup.available(it) }

    fun catchupUrl(channel: Channel, program: Program): String? =
        Catchup.url(store, channel, program.start, program.stop)

    fun membersOfGroup(groupTitle: String): List<Channel> = visibleChannels().filter { it.group == groupTitle }

    private fun programsCacheKey(channel: Channel): String {
        // La source EPG affectée manuellement change le résultat : elle doit donc
        // faire partie de la clé, sinon un cache périmé est servi après
        // affectation d'une nouvelle source.
        val assigned = store.channelEpg[channel.id].orEmpty()
        return channel.id + "\u0001" + assigned
    }

    fun programsFor(channel: Channel): List<Program> {
        val map = epg
        if (map.isEmpty()) return emptyList()
        if (epgVersion != programsCacheVersion) {
            programsCache.clear()
            programsCacheVersion = epgVersion
        }
        val cacheKey = programsCacheKey(channel)
        programsCache[cacheKey]?.let { cached ->
            val offset = store.groupPref(channel.group).epgOffset
            if (offset == 0) return cached
            val shift = offset * 60_000L
            return cached.map { it.copy(start = it.start + shift, stop = it.stop + shift) }
        }

        var programs: List<Program>? = null
        val assigned = store.channelEpg[channel.id]
        if (!assigned.isNullOrBlank()) {
            programs = map[assigned] ?: map[assigned.lowercase(Locale.ROOT)]
        }
        if (programs == null) programs = map[channel.id]
        if (programs == null) {
            val idKey = channel.tvgId.trim().lowercase(Locale.ROOT)
            if (idKey.isNotEmpty()) programs = map[idKey]
        }
        if (programs == null) programs = map[normalizeName(channel.name)]
        if (programs == null) {
            val stripped = normalizeName(
                channel.name.replace(Regex("(?i)\\b(HD|FHD|UHD|SD|4K|H265|HEVC)\\b"), " ")
            )
            programs = map[stripped]
        }
        // Correspondance par alias XMLTV : index O(1) d'abord, puis repli par
        // parcours pour les correspondances partielles (contains).
        if (programs == null && epgAliases.isNotEmpty()) {
            val channelName = normalizeName(channel.name)
            val channelGroup = normalizeName(channel.group)
            var aliasKey: String? = aliasIndex[channelName]
            if (aliasKey == null && channelName.isNotEmpty()) {
                for ((alias, key) in aliasNorm) {
                    if (alias.isEmpty()) continue
                    if (alias == channelName || alias.contains(channelName) ||
                        channelName.contains(alias) ||
                        (channelGroup.isNotBlank() && alias.contains(channelGroup))
                    ) {
                        aliasKey = key
                        break
                    }
                }
            }
            if (aliasKey != null) programs = map[aliasKey] ?: map[aliasKey.lowercase(Locale.ROOT)]
        }
        // Un résultat vide est mémorisé lui aussi : sans cela, chaque passage
        // refaisait tout le parcours des alias pour les milliers de chaînes
        // sans guide, à chaque rafraîchissement de l'accueil.
        val list = programs ?: emptyList()
        programsCache[cacheKey] = list

        val offset = store.groupPref(channel.group).epgOffset
        if (offset == 0) return list
        val shift = offset * 60_000L
        return list.map { it.copy(start = it.start + shift, stop = it.stop + shift) }
    }

    /** Clés EPG disponibles, pour l'affectation manuelle d'une source à une chaîne. */
    fun epgKeys(): List<String> = epg.keys.sorted()

    /**
     * Filtre l'EPG pour ne garder que les chaînes réellement présentes dans le
     * profil : les sources qui ne contribuent à aucune chaîne visible, ou dont
     * les identifiants ne correspondent à aucune chaîne connue, sont retirés.
     */
    fun pruneEpg() {
        val known = visibleChannels().mapTo(HashSet()) {
            normalizeName(it.id)
        }
        if (known.isEmpty()) return
        // Fusionner les clés alias dans la clé canonique (id de chaîne).
        val merged = LinkedHashMap(epg)
        epgAliases.forEach { (aliasKey, names) ->
            val target = known.firstOrNull { k ->
                names.any { alias -> normalizeName(alias) == k }
            }
            if (target != null && merged.containsKey(aliasKey) && !merged.containsKey(target)) {
                merged[target] = merged.remove(aliasKey) ?: return@forEach
            }
        }
        replaceEpg(merged.filterKeys { key ->
            val lookup = if (key.startsWith("@")) key.substringBefore('@') else key
            known.contains(normalizeName(lookup)) ||
                epgAliases[key]?.any { alias -> known.contains(normalizeName(alias)) } == true
        })
    }

    fun clearEpg() {
        replaceEpg(emptyMap())
        store.clearEpg()
    }

    fun resetMemory() {
        channels = emptyList()
        memoryPlaylistId = ""
        homeChannels = emptyList()
        homeChannelsOwner = ""
        visibleCache = null
        visibleCacheKey = ""
        channelsForCache.clear()
        replaceEpg(emptyMap())
        epgAliases = emptyMap()
        aliasIndex = emptyMap()
        aliasNorm = emptyList()
        programsCache.clear()
        programsCacheVersion = -1
        loaded = false
        stalkerSession = null
        lastError = null
    }

    fun programsForDay(channel: Channel, dayStart: Long): List<Program> {
        val dayEnd = dayStart + 24 * 60 * 60 * 1000L
        return programsFor(channel).filter { it.stop > dayStart && it.start < dayEnd }
    }

    fun programAt(channel: Channel, time: Long = System.currentTimeMillis()): Program? {
        val programs = programsFor(channel)
        if (programs.isEmpty()) return null
        var low = 0
        var high = programs.size - 1
        while (low <= high) {
            val mid = (low + high) / 2
            val program = programs[mid]
            when {
                time < program.start -> high = mid - 1
                time >= program.stop -> low = mid + 1
                else -> return program
            }
        }
        return null
    }

    fun nowNext(channel: Channel): Pair<Program?, Program?> {
        val now = System.currentTimeMillis()
        val programs = programsFor(channel)
        // Recherche binaire du programme en cours (les programmes sont triés).
        var current: Program? = null
        var low = 0
        var high = programs.size - 1
        while (low <= high) {
            val mid = (low + high) / 2
            val program = programs[mid]
            when {
                now < program.start -> high = mid - 1
                now >= program.stop -> low = mid + 1
                else -> { current = program; break }
            }
        }
        if (current == null) {
            val upcoming = programs.firstOrNull { it.start > now }
            return null to upcoming
        }
        val index = programs.indexOfFirst { it.start == current.start && it.title == current.title }
        return current to programs.getOrNull(index + 1)
    }

    /** Nom affiché : nom personnalisé s'il existe, sinon celui de la playlist. */
    fun displayName(channel: Channel): String =
        store.channelNames[channel.id]?.takeIf { it.isNotBlank() } ?: channel.name

    fun isFavorite(id: String): Boolean = store.favorites.contains(id)

    fun toggleFavorite(id: String): Boolean {
        val favorites = store.favorites
        val added = if (favorites.contains(id)) {
            favorites.remove(id)
            false
        } else {
            favorites.add(id)
            true
        }
        store.favorites = favorites
        return added
    }

    fun addRecent(id: String) {
        val list = ArrayList(store.recents)
        list.remove(id)
        list.add(0, id)
        while (list.size > 30) list.removeAt(list.size - 1)
        store.recents = list
    }

    /** Chaînes regardées récemment, dans l'ordre de l'historique (accueil). */
    fun recentChannels(limit: Int = 20): List<Channel> {
        val ids = store.recents
        if (ids.isEmpty()) return emptyList()
        if (!loadedForActivePlaylist() || channels.isEmpty()) {
            runCatching { loadFromCache() }
        }
        val source = if (loadedForActivePlaylist() && channels.isNotEmpty()) visibleChannels()
        else channels
        if (source.isEmpty()) return emptyList()
        val byId = HashMap<String, Channel>(source.size * 2)
        for (ch in source) byId[ch.id] = ch
        return ids.mapNotNull { byId[it] }.take(limit)
    }

    /** Chaîne visible uniquement : une chaîne masquée n'est jamais résolue. */
    fun channelById(id: String): Channel? = visibleChannels().firstOrNull { it.id == id }

    // ---------- Contrôle parental ----------

    fun isAdult(channel: Channel): Boolean = Adult.matches(channel.name, channel.group)

    fun isLocked(channel: Channel): Boolean {
        if (!store.parentalEnabled || store.parentalPin.isBlank()) return false
        if (store.lockedChannels.contains(channel.id)) return true
        if (store.lockedGroups.contains(channel.group)) return true
        return store.lockAdult && isAdult(channel)
    }

    fun clearCache() {
        store.clearCache()
        resetMemory()
    }

    /** Vide le cache disque d'une IPTV précise (et la mémoire si c'est l'active). */
    fun clearCacheForPlaylist(id: String) {
        store.clearCacheForPlaylist(id)
        if (id == store.activePlaylistId) resetMemory()
    }

    /** Taille du cache disque d'une IPTV précise, en octets. */
    fun cacheSizeForPlaylist(id: String): Long =
        store.cacheSizeForPlaylist(id)

    /**
     * Repli multi-playlist sur le direct : cherche une chaîne équivalente (flux
     * HTTP direct) dans les autres playlists enregistrées en cache, sans changer
     * la playlist active.
     */
    suspend fun findLiveFailoverChannel(
        channelName: String,
        preferHevc: Boolean,
        triedKeys: Set<String>
    ): Pair<PlaylistConfig, Channel>? = withContext(Dispatchers.IO) {
        fun baseKey(name: String): String = name.lowercase(Locale.ROOT)
            .replace(Regex("\\b(4k|uhd|fhd|hd|sd|hevc|h265|1080p|720p|480p|low|hq|backup|fr|france)\\b"), " ")
            .replace(Regex("[^a-z0-9]+"), " ")
            .trim()
        fun isHevc(name: String): Boolean {
            val u = name.uppercase(Locale.ROOT)
            return u.contains("HEVC") || u.contains("H265") || u.contains("H.265")
        }
        fun qualityRank(name: String): Int {
            val u = name.uppercase(Locale.ROOT)
            return when {
                u.contains("4K") || u.contains("UHD") || u.contains("2160") -> 4
                u.contains("FHD") || u.contains("1080") -> 3
                u.contains("HD") || u.contains("720") -> 2
                u.contains("SD") || u.contains("480") || u.contains("LOW") -> 1
                else -> 2
            }
        }
        val targetKey = baseKey(channelName)
        if (targetKey.length < 2) return@withContext null
        val activeId = store.activePlaylistId
        val others = store.playlists.filter { it.id != activeId && it.id.isNotBlank() }
        var best: Pair<PlaylistConfig, Channel>? = null
        var bestScore = Int.MIN_VALUE
        for (pl in others) {
            val list = runCatching { store.loadChannelsForPlaylist(pl.id) }.getOrDefault(emptyList())
            for (ch in list) {
                val url = ch.url.trim()
                if (!url.startsWith("http://", ignoreCase = true) &&
                    !url.startsWith("https://", ignoreCase = true)
                ) continue
                if (url.contains("127.0.0.1") || url.contains("localhost")) continue
                val key = "ext:${pl.id}:${ch.id}"
                if (key in triedKeys) continue
                if (baseKey(ch.name) != targetKey) continue
                val rank = qualityRank(ch.name)
                var score = when (rank) {
                    2 -> 30
                    1 -> 25
                    3 -> 15
                    else -> 5
                }
                if (preferHevc && isHevc(ch.name)) score += 20
                if (score > bestScore) {
                    bestScore = score
                    best = pl to ch
                }
            }
        }
        best
    }
}
