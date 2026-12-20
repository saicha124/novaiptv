export default {
  async fetch(request, env) {
    const url = new URL(request.url);

    // Point d'entrée pour les synopsis TMDB (clé côté serveur uniquement).
    if (url.pathname === "/synopsis" || url.pathname === "/api/synopsis") {
      return handleSynopsis(url, env);
    }
    // Classement TMDB (top films / top séries du moment).
    if (url.pathname === "/trending" || url.pathname === "/api/trending") {
      return handleTrending(url, env);
    }

    // Découverte de films récents pour le film du jour.
    if (url.pathname === "/discover" || url.pathname === "/api/discover") {
      return handleDiscover(url, env);
    }

    if (url.pathname.endsWith(".apk") || url.pathname.endsWith(".zip")) {
      const asset = await env.ASSETS.fetch(request);
      const headers = new Headers(asset.headers);
      const name = url.pathname.split("/").pop() || "NovaTV.apk";
      headers.set(
        "Content-Type",
        url.pathname.endsWith(".zip")
          ? "application/zip"
          : "application/vnd.android.package-archive"
      );
      headers.set("Content-Disposition", `attachment; filename="${name}"`);
      headers.set("Cache-Control", "public, max-age=300");
      return new Response(asset.body, { status: asset.status, headers });
    }
    return env.ASSETS.fetch(request);
  },
};

const TMDB_IMG = "https://image.tmdb.org/t/p/";

function json(data, status = 200) {
  return new Response(JSON.stringify(data), {
    status,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Access-Control-Allow-Origin": "*",
      "Cache-Control": "public, max-age=3600",
    },
  });
}

function monthsAgoDate(months) {
  const d = new Date();
  d.setMonth(d.getMonth() - months);
  return d.toISOString().slice(0, 10);
}

async function handleDiscover(url, env) {
  const key = env.TMDB_API_KEY;
  const type = url.searchParams.get("type") === "tv" ? "tv" : "movie";
  if (!key) return json({ error: "no_key" }, 503);
  const pages = Math.min(
    Math.max(parseInt(url.searchParams.get("pages") || "5", 10) || 5, 1),
    10
  );
  const now = new Date();
  const today = now.toISOString().slice(0, 10);
  const yearParam = parseInt(url.searchParams.get("year") || "", 10) || 0;
  // Année demandée (films de l'année en cours) : du 1er janvier à aujourd'hui.
  const start = yearParam >= 2000 ? `${yearParam}-01-01` : monthsAgoDate(24);
  const end = yearParam >= 2000
    ? (yearParam === now.getFullYear() ? today : `${yearParam}-12-31`)
    : today;
  const minVotes = yearParam >= 2000 ? 10 : 100;
  const minAverage = yearParam >= 2000 ? 5.5 : 6;
  const endpoint = type === "tv" ? "tv" : "movie";
  const dateParamGte = type === "tv" ? "first_air_date.gte" : "primary_release_date.gte";
  const dateParamLte = type === "tv" ? "first_air_date.lte" : "primary_release_date.lte";
  const results = [];
  const seen = new Set();
  for (let p = 1; p <= pages; p++) {
    let tmdbUrl = `https://api.themoviedb.org/3/discover/${endpoint}?api_key=${encodeURIComponent(
      key
    )}&language=fr-FR&include_adult=false&include_video=false&sort_by=popularity.desc&vote_average.gte=${minAverage}&vote_count.gte=${minVotes}&${dateParamGte}=${start}&${dateParamLte}=${end}&page=${p}`;
    if (type === "movie") tmdbUrl += `&with_release_type=2|3`;
    let res;
    try {
      res = await fetch(tmdbUrl);
    } catch (e) {
      return json({ error: "network" }, 502);
    }
    if (!res.ok) return json({ error: "discover_failed" }, 502);
    const data = await res.json();
    const list = Array.isArray(data.results) ? data.results : [];
    for (const r of list) {
      const id = r.id;
      const title = (type === "tv" ? r.name : r.title) || "";
      const original = (type === "tv" ? r.original_name : r.original_title) || "";
      const dateStr = (type === "tv" ? r.first_air_date : r.release_date) || "";
      if (!title || seen.has(id)) continue;
      seen.add(id);
      results.push({
        tmdbId: id,
        title: String(title).trim(),
        french: String(r.overview || "").trim().length > 0,
        originalTitle: String(original).trim(),
        originalLanguage: r.original_language || "",
        overview: (r.overview || "").trim(),
        releaseDate: String(dateStr).trim(),
        poster: r.poster_path ? `${TMDB_IMG}w500${r.poster_path}` : "",
        backdrop: r.backdrop_path ? `${TMDB_IMG}w1280${r.backdrop_path}` : "",
        popularity: typeof r.popularity === "number" ? r.popularity : 0,
        voteAverage: typeof r.vote_average === "number" ? r.vote_average : 0,
        voteCount: typeof r.vote_count === "number" ? r.vote_count : 0,
        genreIds: Array.isArray(r.genre_ids) ? r.genre_ids : [],
      });
      if (results.length >= 200) break;
    }
    if (results.length >= 200) break;
    if (list.length === 0) break;
  }
  return json({ results });
}

async function handleTrending(url, env) {
  const key = env.TMDB_API_KEY;
  const type = url.searchParams.get("type") === "tv" ? "tv" : "movie";
  if (!key) return json({ error: "no_key" }, 503);
  const tmdbType = type === "tv" ? "tv" : "movie";
  const tmdbUrl = `https://api.themoviedb.org/3/trending/${tmdbType}/week?api_key=${encodeURIComponent(
    key
  )}&language=fr-FR`;
  let res;
  try {
    res = await fetch(tmdbUrl);
  } catch (e) {
    return json({ error: "network" }, 502);
  }
  if (!res.ok) return json({ error: "trending_failed" }, 502);
  const data = await res.json();
  const results = Array.isArray(data.results) ? data.results : [];
  const out = [];
  const seen = new Set();
  // Tri par popularité TMDB décroissante (le classement /trending est déjà
  // ordonné, mais on re-trie pour être sûr et on déduplique par id TMDB).
  const sorted = results.slice().sort((a, b) => (b.popularity || 0) - (a.popularity || 0));
  for (const r of sorted) {
    const title = (type === "tv" ? r.name : r.title) || "";
    const original = (type === "tv" ? r.original_name : r.original_title) || "";
    const dateStr = (type === "tv" ? r.first_air_date : r.release_date) || "";
    const year = parseInt(dateStr.slice(0, 4), 10) || 0;
    const tmdbId = r.id || 0;
    if (!title) continue;
    if (tmdbId && seen.has("id:" + tmdbId)) continue;
    if (seen.has(title.toLowerCase())) continue;
    if (tmdbId) seen.add("id:" + tmdbId);
    seen.add(title.toLowerCase());
    out.push({
      tmdbId,
      title: title.trim(),
      original_title: original.trim(),
      year,
      popularity: typeof r.popularity === "number" ? r.popularity : 0,
      vote_average: typeof r.vote_average === "number" ? r.vote_average : 0,
      vote_count: typeof r.vote_count === "number" ? r.vote_count : 0,
      release_date: String(dateStr).trim(),
    });
    if (out.length >= 40) break;
  }
  return json({ results: out });
}

function cleanTitle(t) {
  return String(t || "")
    .replace(/\[[^\]]*\]/g, " ")
    .replace(/\([^)]*\)/g, " ")
    .replace(/\b(4K|UHD|FHD|HD|HEVC|H265|H\.265)\b/gi, " ")
    .replace(/\b(19|20)\d{2}\b/g, " ")
    .replace(/\s+/g, " ")
    .trim();
}

async function handleSynopsis(url, env) {
  const key = env.TMDB_API_KEY;
  const title = (url.searchParams.get("title") || "").trim();
  const year = parseInt(url.searchParams.get("year") || "0", 10) || 0;
  const type = url.searchParams.get("type") === "tv" ? "tv" : "movie";

  if (!title) return json({ error: "missing_title" }, 400);
  if (!key) return json({ error: "no_key" }, 503);

  const cleaned = cleanTitle(title);
  if (cleaned.length < 2) return json({ error: "bad_title" }, 400);

  const endpoint = type === "tv" ? "tv" : "movie";
  const yearParam = type === "tv" ? "first_air_date_year" : "year";

  // 1. Recherche TMDB.
  let searchUrl = `https://api.themoviedb.org/3/search/${endpoint}?api_key=${encodeURIComponent(
    key
  )}&query=${encodeURIComponent(cleaned)}&language=fr-FR`;
  if (year) searchUrl += `&${yearParam}=${year}`;

  let searchRes;
  try {
    searchRes = await fetch(searchUrl);
  } catch (e) {
    return json({ error: "network" }, 502);
  }
  if (!searchRes.ok) return json({ error: "search_failed" }, 502);
  const searchData = await searchRes.json();
  const results = Array.isArray(searchData.results) ? searchData.results : [];
  if (results.length === 0) return json({ error: "not_found" }, 404);

  // Quand l'année manque, on n'accepte qu'un titre exact : pas de
  // synopsis attaché au mauvais film sur un titre générique (« Michael »…).
  const exactMatches = results.filter((r) => {
    const rt = (type === "tv" ? r.name : r.title) || "";
    return rt.trim().toLowerCase() === cleaned.toLowerCase();
  });

  // Choisir le résultat le plus sûr : même année si possible, titre proche.
  // Le français passe devant : un résultat dont le synopsis est déjà présent
  // en français (champ overview non vide) est préféré aux résultats anglais.
  const pool = !year && exactMatches.length > 0 ? exactMatches : results;
  if (!year && exactMatches.length === 0) {
    return json({ error: "not_found" }, 404);
  }
  const score = (r) => {
    let s = 0;
    const d = type === "tv" ? r.first_air_date : r.release_date;
    if (year && d && parseInt(d.slice(0, 4), 10) === year) s += 3;
    if (r.overview && String(r.overview).trim()) s += 2;
    const rt = (type === "tv" ? r.name : r.title) || "";
    const rtlc = rt.toLowerCase();
    const cl = cleaned.toLowerCase();
    if (rtlc === cl) s += 2;
    else if (rtlc.includes(cl) || cl.includes(rtlc)) s += 1;
    if (typeof r.popularity === "number") s += Math.min(r.popularity, 5) / 5;
    return s;
  };
  let pick = pool.slice().sort((a, b) => score(b) - score(a))[0];
  if (year) {
    const sameYear = results.find((r) => {
      const d = type === "tv" ? r.first_air_date : r.release_date;
      return d && parseInt(d.slice(0, 4), 10) === year;
    });
    // Ne pas casser la préférence année si un résultat de la même année existe.
    if (sameYear && score(sameYear) >= score(pick) - 1) pick = sameYear;
  }
  const resultTitle = (type === "tv" ? pick.name : pick.title) || "";
  const resultTitleLc = resultTitle.toLowerCase();
  const cleanedLc = cleaned.toLowerCase();
  // Refuser une correspondance trop lâche quand l'année ne colle pas.
  const resultYear = parseInt(
    ((type === "tv" ? pick.first_air_date : pick.release_date) || "").slice(0, 4),
    10
  );
  const titleMatches =
    resultTitleLc === cleanedLc || resultTitleLc.includes(cleanedLc) || cleanedLc.includes(resultTitleLc);
  if (year && resultYear && Math.abs(resultYear - year) > 1 && !titleMatches) {
    return json({ error: "not_found" }, 404);
  }

  const id = pick.id;
  if (!id) return json({ error: "not_found" }, 404);

  // 2. Détails + crédits en français.
  const detailUrl = `https://api.themoviedb.org/3/${endpoint}/${id}?api_key=${encodeURIComponent(
    key
  )}&language=fr-FR&append_to_response=credits`;
  let detailRes;
  try {
    detailRes = await fetch(detailUrl);
  } catch (e) {
    return json({ error: "network" }, 502);
  }
  if (!detailRes.ok) return json({ error: "details_failed" }, 502);
  const d = await detailRes.json();

  let overview = (d.overview || "").trim();
  let french = true;
  // Dernier recours : anglais, annoncé comme tel.
  if (!overview) {
    const enUrl = `https://api.themoviedb.org/3/${endpoint}/${id}?api_key=${encodeURIComponent(
      key
    )}&language=en-US&append_to_response=credits`;
    try {
      const enRes = await fetch(enUrl);
      if (enRes.ok) {
        const enD = await enRes.json();
        overview = (enD.overview || "").trim();
        french = false;
        if (enD.credits) d.credits = enD.credits;
      }
    } catch (e) {}
  }
  if (!overview) return json({ error: "no_plot" }, 404);

  // Métadonnées.
  const titleOut = (type === "tv" ? d.name : d.title) || resultTitle;
  const originalTitle = (type === "tv" ? d.original_name : d.original_title) || "";
  const dateStr2 = (type === "tv" ? d.first_air_date : d.release_date) || "";
  const yearOut = parseInt(dateStr2.slice(0, 4), 10) || year || 0;
  const genres = Array.isArray(d.genres) ? d.genres.map((g) => g.name).filter(Boolean) : [];
  const duration =
    type === "tv"
      ? d.number_of_seasons
        ? `${d.number_of_seasons} saison(s)`
        : ""
      : d.runtime
      ? `${d.runtime} min`
      : "";
  const rating = typeof d.vote_average === "number" ? d.vote_average.toFixed(1) : "";
  const poster = d.poster_path ? `${TMDB_IMG}w500${d.poster_path}` : "";
  const backdrop = d.backdrop_path ? `${TMDB_IMG}w1280${d.backdrop_path}` : "";

  let cast = [];
  let director = "";
  if (d.credits) {
    if (Array.isArray(d.credits.cast)) {
      cast = d.credits.cast.slice(0, 8).map((c) => c.name).filter(Boolean);
    }
    if (Array.isArray(d.credits.crew)) {
      const dir = d.credits.crew.find(
        (c) => c.job === "Director" || c.job === "Creator" || c.department === "Directing"
      );
      if (dir) director = dir.name || "";
    }
  }

  return json({
    plot: overview,
    source: french ? "TMDB en français" : "TMDB en anglais",
    french,
    title: titleOut,
    original_title: originalTitle,
    year: yearOut,
    genres,
    duration,
    rating,
    poster,
    backdrop,
    cast,
    director,
  });
}