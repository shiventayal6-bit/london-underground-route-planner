package journeyplan

import io.ktor.http.ContentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.serialization.Serializable

// ── JSON response shapes ──────────────────────────────────────────────────────

@Serializable
data class StationDto(val name: String, val lat: Double, val lon: Double, val colour: String)

@Serializable
data class LegDto(
  val from: String,
  val to: String,
  val line: String,
  val duration: Int,
  val colour: String,
  val stations: List<String>
)

@Serializable
data class RouteDto(val duration: Int, val changes: Int, val legs: List<LegDto>)

@Serializable
data class RoutesResponseDto(val routes: List<RouteDto>? = null, val error: String? = null)

@Serializable
data class LineDisruptionDto(
  val id: String,
  val name: String,
  val severity: Int,
  val description: String,
  val reason: String
)

// ── Disruption cache (60 s TTL) ───────────────────────────────────────────────

private var disruptionCache: List<LineDisruptionDto> = emptyList()
private var disruptionCacheTimestamp: Long = 0L

// ── Official TfL line colours ─────────────────────────────────────────────────

private fun lineColour(lineName: String): String = when {
  lineName.contains("Bakerloo",      ignoreCase = true) -> "#B36305"
  lineName.contains("Central",       ignoreCase = true) -> "#E32017"
  lineName.contains("Circle",        ignoreCase = true) -> "#FFD300"
  lineName.contains("District",      ignoreCase = true) -> "#00782A"
  lineName.contains("Hammersmith",   ignoreCase = true) -> "#F3A9BB"
  lineName.contains("Jubilee",       ignoreCase = true) -> "#A0A5A9"
  lineName.contains("Metropolitan",  ignoreCase = true) -> "#9B0056"
  lineName.contains("Northern",      ignoreCase = true) -> "#333333"
  lineName.contains("Piccadilly",    ignoreCase = true) -> "#003688"
  lineName.contains("Victoria",      ignoreCase = true) -> "#0098D4"
  lineName.contains("Waterloo",      ignoreCase = true) -> "#95CDBA"
  lineName.contains("Elizabeth",     ignoreCase = true) -> "#6950A1"
  lineName.contains("DLR",           ignoreCase = true) -> "#00A4A7"
  lineName.contains("Overground",    ignoreCase = true) -> "#EE7C0E"
  else                                                   -> "#868F98"
}

// ── Server entry point ────────────────────────────────────────────────────────

fun startServer(map: SubwayMap) {
  val port = System.getenv("PORT")?.toIntOrNull() ?: 8080
  embeddedServer(Netty, port = port) {
    install(ContentNegotiation) { json() }

    routing {

      get("/") {
        call.respondText(htmlPage(), ContentType.Text.Html)
      }

      get("/stations") {
        val stationColours = mutableMapOf<String, String>()
        for (seg in map.segments) {
          stationColours.putIfAbsent(seg.station1.name, lineColour(seg.line.linename))
          stationColours.putIfAbsent(seg.station2.name, lineColour(seg.line.linename))
        }
        call.respond(
          map.stations()
            .filter { it.lat != 0.0 || it.lon != 0.0 }
            .map { StationDto(it.name, it.lat, it.lon, stationColours[it.name] ?: "#868F98") }
        )
      }

      get("/disruptions") {
        val now = System.currentTimeMillis()
        if (now - disruptionCacheTimestamp > 60_000L) {
          disruptionCache = fetchDisruptions()
          disruptionCacheTimestamp = now
        }
        call.respond(disruptionCache)
      }

      get("/route") {
        val fromParam = call.request.queryParameters["from"]?.trim() ?: ""
        val toParam   = call.request.queryParameters["to"]?.trim()   ?: ""

        val origin = map.stations().find { it.name.contains(fromParam, ignoreCase = true) }
        val dest   = map.stations().find { it.name.contains(toParam,   ignoreCase = true) }

        when {
          fromParam.isEmpty() || toParam.isEmpty() ->
            call.respond(RoutesResponseDto(error = "Please provide both 'from' and 'to' query parameters."))
          origin == null ->
            call.respond(RoutesResponseDto(error = "Station '$fromParam' not found. Try a partial name like 'Bank' or 'Victoria'."))
          dest == null ->
            call.respond(RoutesResponseDto(error = "Station '$toParam' not found. Try a partial name like 'Bank' or 'Victoria'."))
          origin == dest ->
            call.respond(RoutesResponseDto(error = "Origin and destination are the same station (${origin.name})."))
          else -> {
            val routes = map.routesFrom(origin, dest)
            if (routes.isEmpty())
              call.respond(RoutesResponseDto(error = "No routes found from '${origin.name}' to '${dest.name}'."))
            else
              call.respond(RoutesResponseDto(routes = routes.map { it.toDto() }))
          }
        }
      }
    }
  }.start(wait = true)
}

// ── Route → DTO conversion ────────────────────────────────────────────────────

private fun Route.toDto(): RouteDto {
  val legs = mutableListOf<LegDto>()
  var legFrom     = segments.first().station1
  var legLine     = segments.first().line
  var legMins     = 0
  var legStations = mutableListOf<String>(legFrom.name)

  for (seg in segments) {
    if (seg.line == legLine) {
      legMins += seg.time
      legStations.add(seg.station2.name)
    } else {
      legs.add(
        LegDto(legFrom.name, seg.station1.name, legLine.toString(), legMins,
          lineColour(legLine.linename), legStations.toList())
      )
      legFrom     = seg.station1
      legLine     = seg.line
      legMins     = seg.time
      legStations = mutableListOf(seg.station1.name, seg.station2.name)
    }
  }
  legs.add(
    LegDto(legFrom.name, segments.last().station2.name, legLine.toString(), legMins,
      lineColour(legLine.linename), legStations.toList())
  )
  return RouteDto(duration = totalDuration(), changes = totalChanges(), legs = legs)
}

// ── Embedded HTML page ────────────────────────────────────────────────────────

private fun htmlPage(): String = """
<!DOCTYPE html>
<html lang="en">
<head>
  <meta charset="UTF-8">
  <meta name="viewport" content="width=device-width, initial-scale=1.0">
  <title>London Underground Route Planner</title>
  <link rel="preconnect" href="https://fonts.googleapis.com">
  <link rel="preconnect" href="https://fonts.gstatic.com" crossorigin>
  <link href="https://fonts.googleapis.com/css2?family=Inter:wght@400;500;600;700;800&display=swap" rel="stylesheet">
  <link rel="stylesheet" href="https://unpkg.com/leaflet@1.9.4/dist/leaflet.css"/>
  <style>
    /* ── Reset & base ──────────────────────────────────────────────────────── */
    *, *::before, *::after { box-sizing: border-box; margin: 0; padding: 0; }
    :root {
      --bg:          #0a0e1a;
      --bg2:         #0d1635;
      --glass:       rgba(255,255,255,0.055);
      --glass-b:     rgba(255,255,255,0.10);
      --glass-hover: rgba(255,255,255,0.085);
      --text:        #e2e6f0;
      --muted:       rgba(226,230,240,0.50);
      --red:         #E32017;
      --blue:        #003688;
      --teal:        #0d9488;
      --green:       #16a34a;
      --radius:      16px;
      --t:           300ms ease;
    }
    html { scroll-behavior: smooth; }
    body {
      font-family: 'Inter', -apple-system, BlinkMacSystemFont, sans-serif;
      background: var(--bg);
      color: var(--text);
      min-height: 100vh;
      -webkit-font-smoothing: antialiased;
    }

    /* ── Header ────────────────────────────────────────────────────────────── */
    .header-bg {
      background: linear-gradient(160deg, #0d1635 0%, #0a0e1a 60%, #120a1a 100%);
      border-bottom: 1px solid rgba(255,255,255,0.07);
      padding: 48px 20px 40px;
      margin-bottom: 36px;
    }
    header { max-width: 700px; margin: 0 auto; }
    h1 {
      font-size: clamp(1.7rem, 4vw, 2.6rem);
      font-weight: 800;
      letter-spacing: -0.03em;
      line-height: 1.1;
      color: #fff;
      margin-bottom: 10px;
    }
    .grad-text {
      background: linear-gradient(90deg, var(--red) 0%, #6950A1 60%, var(--blue) 100%);
      -webkit-background-clip: text;
      -webkit-text-fill-color: transparent;
      background-clip: text;
    }
    .h-underline {
      width: 56px; height: 3px; border-radius: 2px;
      background: linear-gradient(90deg, var(--red), var(--blue));
      margin: 10px 0 14px;
    }
    .subtitle {
      display: flex; align-items: center; gap: 8px;
      font-size: 0.9rem; color: var(--muted); font-weight: 500;
    }
    .live-dot {
      display: inline-block; width: 8px; height: 8px;
      background: #22c55e; border-radius: 50%;
      box-shadow: 0 0 6px #22c55e;
      animation: live-pulse 2.2s ease-in-out infinite;
      flex-shrink: 0;
    }
    @keyframes live-pulse {
      0%, 100% { opacity: 1; box-shadow: 0 0 6px #22c55e; }
      50%       { opacity: 0.45; box-shadow: 0 0 2px #22c55e; }
    }

    /* ── Container ─────────────────────────────────────────────────────────── */
    .container { max-width: 700px; margin: 0 auto; padding: 0 20px 60px; }

    /* ── Glass card ────────────────────────────────────────────────────────── */
    .glass {
      background: var(--glass);
      backdrop-filter: blur(24px);
      -webkit-backdrop-filter: blur(24px);
      border: 1px solid var(--glass-b);
      border-radius: var(--radius);
    }

    /* ── Search card ───────────────────────────────────────────────────────── */
    .search-card { padding: 22px; margin-bottom: 24px; }
    .search-row  { display: flex; gap: 12px; flex-wrap: wrap; align-items: flex-end; }
    .input-wrap  { position: relative; flex: 1; min-width: 140px; }
    .input-label {
      display: block; margin-bottom: 6px;
      font-size: 0.72rem; font-weight: 700; letter-spacing: 0.08em;
      text-transform: uppercase; color: var(--muted);
    }
    .dark-input {
      width: 100%; padding: 11px 14px;
      background: rgba(255,255,255,0.07);
      border: 1px solid rgba(255,255,255,0.12);
      border-radius: 10px;
      color: var(--text);
      font-family: inherit;
      font-size: 0.95rem;
      transition: border-color var(--t), box-shadow var(--t), background var(--t);
    }
    .dark-input::placeholder { color: rgba(226,230,240,0.30); }
    .dark-input:focus {
      outline: none;
      border-color: rgba(0,54,136,0.8);
      background: rgba(255,255,255,0.10);
      box-shadow: 0 0 0 3px rgba(0,54,136,0.25), 0 0 24px rgba(0,54,136,0.12);
    }
    .arrive-wrap { min-width: 110px; }
    .arrive-wrap .dark-input[type="time"] { padding: 10px 10px; color-scheme: dark; }

    /* Search button */
    .search-btn {
      display: flex; align-items: center; gap: 8px;
      padding: 11px 22px;
      background: linear-gradient(135deg, #c0180f 0%, var(--red) 50%, #c0180f 100%);
      background-size: 200% 100%;
      color: white; border: none; border-radius: 10px;
      cursor: pointer; font-family: inherit; font-size: 0.95rem; font-weight: 700;
      letter-spacing: 0.01em; white-space: nowrap; align-self: flex-end;
      box-shadow: 0 4px 16px rgba(227,32,23,0.35);
      transition: background-position var(--t), transform var(--t), box-shadow var(--t);
      animation: btn-glow 3s ease-in-out infinite;
    }
    .search-btn:hover {
      background-position: 100% 0;
      transform: translateY(-2px);
      box-shadow: 0 8px 24px rgba(227,32,23,0.50);
      animation: none;
    }
    .search-btn:active { transform: translateY(0); }
    @keyframes btn-glow {
      0%, 100% { box-shadow: 0 4px 16px rgba(227,32,23,0.35); }
      50%       { box-shadow: 0 4px 22px rgba(227,32,23,0.55); }
    }
    .btn-arrow { font-size: 1.1rem; transition: transform var(--t); }
    .search-btn:hover .btn-arrow { transform: translateX(3px); }

    /* ── Autocomplete ──────────────────────────────────────────────────────── */
    .ac-list {
      display: none;
      position: absolute; top: calc(100% + 4px); left: 0; right: 0;
      background: #131929;
      border: 1px solid rgba(255,255,255,0.13);
      border-radius: 12px;
      max-height: 220px; overflow-y: auto;
      z-index: 9999;
      box-shadow: 0 16px 40px rgba(0,0,0,0.6);
      animation: ac-fade-in 0.15s ease;
    }
    @keyframes ac-fade-in {
      from { opacity: 0; transform: translateY(-6px); }
      to   { opacity: 1; transform: translateY(0); }
    }
    .ac-item {
      display: flex; align-items: center; gap: 10px;
      padding: 10px 14px; cursor: pointer;
      font-size: 0.9rem; color: var(--text);
      border-bottom: 1px solid rgba(255,255,255,0.05);
      transition: background var(--t);
    }
    .ac-item:last-child { border-bottom: none; }
    .ac-item:first-child { border-radius: 12px 12px 0 0; }
    .ac-item:last-child  { border-radius: 0 0 12px 12px; }
    .ac-item:only-child  { border-radius: 12px; }
    .ac-item:hover, .ac-item.ac-active {
      background: rgba(255,255,255,0.07); color: #fff;
    }
    .ac-dot {
      width: 9px; height: 9px; border-radius: 50%; flex-shrink: 0;
      box-shadow: 0 0 4px rgba(255,255,255,0.3);
    }

    /* ── Map ───────────────────────────────────────────────────────────────── */
    #map {
      width: 100%; height: 550px; border-radius: var(--radius);
      border: 1px solid var(--glass-b);
      box-shadow: 0 8px 32px rgba(0,0,0,0.5);
      margin-bottom: 24px; overflow: hidden;
    }
    /* Leaflet controls on dark map */
    .leaflet-control-zoom a {
      background: rgba(13,22,53,0.90) !important;
      color: var(--text) !important;
      border-color: rgba(255,255,255,0.12) !important;
      transition: background var(--t) !important;
    }
    .leaflet-control-zoom a:hover { background: rgba(30,45,90,0.95) !important; }
    .leaflet-control-attribution {
      background: rgba(10,14,26,0.75) !important;
      color: rgba(255,255,255,0.4) !important;
      font-size: 0.68rem !important;
    }
    .leaflet-control-attribution a { color: rgba(255,255,255,0.5) !important; }

    /* Pin markers */
    .pin-wrap { position: relative; width: 32px; height: 32px; cursor: grab; }
    .pin-ring {
      position: absolute; inset: 0; border-radius: 50%;
      background: var(--pc); opacity: 0;
      animation: pin-pulse 2s ease-out infinite;
    }
    .pin-ring.r2 { animation-delay: 0.6s; }
    .pin-core {
      position: absolute; top: 50%; left: 50%;
      transform: translate(-50%,-50%);
      width: 16px; height: 16px; border-radius: 50%;
      background: var(--pc); border: 3px solid white;
      box-shadow: 0 2px 10px rgba(0,0,0,0.5);
      z-index: 2;
    }
    @keyframes pin-pulse {
      0%   { transform: scale(0.4); opacity: 0.7; }
      100% { transform: scale(1.6); opacity: 0; }
    }

    /* Pin tooltip */
    .pin-tip {
      background: rgba(13,22,53,0.92); color: #fff; border: 1px solid rgba(255,255,255,0.12);
      border-radius: 6px; padding: 3px 9px; font-family: 'Inter', sans-serif;
      font-size: 0.75rem; font-weight: 600; white-space: nowrap;
      box-shadow: 0 4px 12px rgba(0,0,0,0.4);
    }
    .pin-tip::before { border-top-color: rgba(13,22,53,0.92) !important; }

    /* ── Disruption banners ────────────────────────────────────────────────── */
    .disruption-banner {
      display: flex; align-items: flex-start; gap: 12px;
      background: linear-gradient(135deg, rgba(127,29,29,0.6) 0%, rgba(153,27,27,0.4) 100%);
      border: 1px solid rgba(239,68,68,0.35);
      border-radius: 12px; padding: 14px 16px; margin-bottom: 10px;
      font-size: 0.88rem; color: #fecaca;
      animation: disruption-in 0.3s ease, shake 0.5s ease 0.35s;
    }
    .disruption-banner.minor {
      background: linear-gradient(135deg, rgba(120,83,0,0.6) 0%, rgba(146,64,14,0.4) 100%);
      border-color: rgba(251,191,36,0.35); color: #fef08a;
    }
    .disruption-icon { font-size: 1.1rem; flex-shrink: 0; margin-top: 1px; }
    @keyframes disruption-in {
      from { opacity: 0; transform: translateY(-8px); }
      to   { opacity: 1; transform: translateY(0); }
    }
    @keyframes shake {
      0%,100% { transform: translateX(0); }
      20%     { transform: translateX(-5px); }
      40%     { transform: translateX(5px); }
      60%     { transform: translateX(-3px); }
      80%     { transform: translateX(3px); }
    }

    /* ── Share row ─────────────────────────────────────────────────────────── */
    .share-row {
      display: none; align-items: center; gap: 10px;
      margin-bottom: 14px; font-size: 0.85rem; color: var(--muted);
    }
    .copy-btn {
      display: inline-flex; align-items: center; gap: 6px;
      padding: 5px 14px;
      background: transparent;
      border: 1px solid rgba(255,255,255,0.18);
      border-radius: 20px; color: var(--text); cursor: pointer;
      font-family: inherit; font-size: 0.82rem; font-weight: 600;
      transition: background var(--t), border-color var(--t), transform var(--t);
    }
    .copy-btn:hover { background: rgba(255,255,255,0.08); transform: translateY(-1px); }
    .copy-confirm {
      display: none; color: #4ade80; font-weight: 600; font-size: 0.82rem;
      animation: pop-in 0.2s ease;
    }
    @keyframes pop-in {
      from { opacity: 0; transform: scale(0.8); }
      to   { opacity: 1; transform: scale(1); }
    }

    /* ── Sort row ──────────────────────────────────────────────────────────── */
    .sort-row {
      display: none; align-items: center; gap: 8px;
      margin-bottom: 18px;
    }
    .sort-label { font-size: 0.8rem; color: var(--muted); font-weight: 600; margin-right: 2px; }
    .sort-btn {
      padding: 6px 18px;
      border: 1px solid rgba(255,255,255,0.18);
      border-radius: 20px; background: transparent;
      color: var(--muted); cursor: pointer; font-family: inherit;
      font-size: 0.84rem; font-weight: 600;
      transition: background var(--t), color var(--t), border-color var(--t), transform var(--t);
    }
    .sort-btn.active {
      background: rgba(0,54,136,0.6);
      border-color: rgba(0,54,136,0.8);
      color: #fff;
      box-shadow: 0 0 12px rgba(0,54,136,0.4);
    }
    .sort-btn:not(.active):hover { background: rgba(255,255,255,0.07); color: var(--text); }

    /* ── Route cards ───────────────────────────────────────────────────────── */
    .route-card {
      background: var(--glass);
      backdrop-filter: blur(20px);
      -webkit-backdrop-filter: blur(20px);
      border: 1px solid var(--glass-b);
      border-left: 4px solid var(--card-accent, var(--red));
      border-radius: 0 var(--radius) var(--radius) 0;
      padding: 18px 22px;
      margin-bottom: 14px;
      animation: card-slide-in 0.35s ease backwards;
      transition: transform var(--t), box-shadow var(--t), background var(--t);
      cursor: default;
    }
    .route-card:hover {
      transform: translateY(-3px);
      background: var(--glass-hover);
      box-shadow: 0 12px 36px rgba(0,0,0,0.4);
    }
    .route-card:nth-child(1) { animation-delay:  0ms; }
    .route-card:nth-child(2) { animation-delay: 80ms; }
    .route-card:nth-child(3) { animation-delay: 160ms; }
    @keyframes card-slide-in {
      from { opacity: 0; transform: translateY(18px); }
      to   { opacity: 1; transform: translateY(0); }
    }

    /* Card header row */
    .route-header {
      display: flex; align-items: center; gap: 8px; flex-wrap: wrap;
      margin-bottom: 14px; font-weight: 700; font-size: 0.95rem; color: #fff;
    }
    .route-num { opacity: 0.6; }

    /* Badges */
    .badge {
      display: inline-flex; align-items: center;
      padding: 3px 12px; border-radius: 20px;
      font-size: 0.75rem; font-weight: 700; letter-spacing: 0.02em;
    }
    .badge-time  { background: rgba(0,54,136,0.55);  color: #93c5fd; border: 1px solid rgba(147,197,253,0.25); }
    .badge-chg   { background: rgba(255,255,255,0.08); color: var(--muted); border: 1px solid rgba(255,255,255,0.12); }
    .badge-leave { background: rgba(13,148,136,0.45); color: #5eead4; border: 1px solid rgba(94,234,212,0.25); }

    /* Legs */
    .legs { display: flex; flex-direction: column; gap: 6px; }
    .leg {
      display: flex; align-items: center; gap: 10px;
      font-size: 0.88rem; color: rgba(226,230,240,0.80);
    }
    .leg-line-dot {
      width: 10px; height: 10px; border-radius: 50%;
      flex-shrink: 0; border: 2px solid rgba(255,255,255,0.3);
    }
    .leg-text { flex: 1; }
    .leg-meta { color: var(--muted); font-size: 0.80rem; }

    /* Last tube footer */
    .last-tube-row {
      display: flex; flex-wrap: wrap; gap: 6px; align-items: center;
      margin-top: 14px; padding-top: 12px;
      border-top: 1px solid rgba(255,255,255,0.07);
    }
    .lt-label { font-size: 0.72rem; color: var(--muted); font-weight: 600; text-transform: uppercase; letter-spacing: 0.06em; }
    .lt-badge {
      padding: 2px 10px; border-radius: 10px;
      font-size: 0.75rem; font-weight: 600;
      background: rgba(255,255,255,0.07); color: var(--muted);
    }
    .lt-badge.warn { background: rgba(251,191,36,0.15); color: #fbbf24; }
    .lt-badge.gone { background: rgba(239,68,68,0.15);  color: #f87171; }

    /* ── Messages ──────────────────────────────────────────────────────────── */
    .msg-error {
      background: rgba(127,29,29,0.45);
      border: 1px solid rgba(239,68,68,0.3);
      border-radius: 12px; padding: 14px 18px;
      color: #fca5a5; font-size: 0.9rem;
    }
    .msg-info { color: var(--muted); padding: 14px 0; font-size: 0.9rem; }

    /* ── Responsive ────────────────────────────────────────────────────────── */
    @media (max-width: 600px) {
      .header-bg { padding: 32px 16px 28px; }
      #map { height: 350px; }
      .search-row { flex-direction: column; }
      .input-wrap, .arrive-wrap { min-width: unset; width: 100%; }
      .search-btn { width: 100%; justify-content: center; }
    }
  </style>
</head>
<body>

<div class="header-bg">
  <div class="container" style="padding-bottom:0">
    <header>
      <h1>London Underground <span class="grad-text">Route Planner</span></h1>
      <div class="h-underline"></div>
      <p class="subtitle">
        <span class="live-dot"></span>
        Powered by live TfL data
      </p>
    </header>
  </div>
</div>

<div class="container">

  <div class="search-card glass">
    <div class="search-row">
      <div class="input-wrap">
        <label class="input-label" for="from">From</label>
        <input id="from" type="text" class="dark-input" placeholder="Search station&hellip;" autocomplete="off">
        <div class="ac-list" id="ac-from"></div>
      </div>
      <div class="input-wrap">
        <label class="input-label" for="to">To</label>
        <input id="to" type="text" class="dark-input" placeholder="Search station&hellip;" autocomplete="off">
        <div class="ac-list" id="ac-to"></div>
      </div>
      <div class="arrive-wrap">
        <label class="input-label" for="arrive-by">Arrive by</label>
        <input id="arrive-by" type="time" class="dark-input">
      </div>
      <button class="search-btn" onclick="search()">
        <span>Find Routes</span>
        <span class="btn-arrow">&#8594;</span>
      </button>
    </div>
  </div>

  <div id="map"></div>
  <div id="disruption-banners"></div>

  <div class="share-row" id="share-row">
    <span>Share route:</span>
    <button class="copy-btn" onclick="copyLink()">
      <span id="copy-icon">&#128279;</span> Copy link
    </button>
    <span class="copy-confirm" id="copy-confirm">&#10003; Copied!</span>
  </div>

  <div class="sort-row" id="sort-row">
    <span class="sort-label">Sort by</span>
    <button class="sort-btn active" id="btn-fastest" onclick="setSortMode('duration')">Fastest</button>
    <button class="sort-btn"        id="btn-changes" onclick="setSortMode('changes')">Fewest Changes</button>
  </div>

  <div id="results"></div>
</div>

<script src="https://unpkg.com/leaflet@1.9.4/dist/leaflet.js"></script>
<script>
  // ── Map (CartoDB dark tiles) ───────────────────────────────────────────────
  var map = L.map('map', { zoomControl: true }).setView([51.505, -0.09], 11);
  L.tileLayer('https://{s}.basemaps.cartocdn.com/dark_all/{z}/{x}/{y}{r}.png', {
    attribution: '&copy; <a href="https://www.openstreetmap.org/copyright">OpenStreetMap</a> &copy; <a href="https://carto.com/attributions">CARTO</a>',
    subdomains: 'abcd',
    maxZoom: 20
  }).addTo(map);

  var stationMarkers = {};
  var routePolylines = [];
  var allStations    = [];
  var allDisruptions = [];

  // ── Pulsing draggable pins ─────────────────────────────────────────────────
  function makePin(colour) {
    return L.divIcon({
      className: '',
      html: '<div class="pin-wrap" style="--pc:' + colour + '">'
          + '<div class="pin-ring"></div>'
          + '<div class="pin-ring r2"></div>'
          + '<div class="pin-core"></div>'
          + '</div>',
      iconSize: [32, 32],
      iconAnchor: [16, 16],
      tooltipAnchor: [16, -10]
    });
  }

  var originMarker = L.marker([51.5081, -0.1247], {
    draggable: true, icon: makePin('#16a34a'), zIndexOffset: 1000
  }).addTo(map).bindTooltip('Origin', { permanent: true, direction: 'top', className: 'pin-tip' });

  var destMarker = L.marker([51.5074, -0.1278], {
    draggable: true, icon: makePin('#ef4444'), zIndexOffset: 1000
  }).addTo(map).bindTooltip('Destination', { permanent: true, direction: 'top', className: 'pin-tip' });

  // ── Haversine distance ─────────────────────────────────────────────────────
  function haversineDist(lat1, lon1, lat2, lon2) {
    var R = 6371000, toRad = function(x) { return x * Math.PI / 180; };
    var dLat = toRad(lat2-lat1), dLon = toRad(lon2-lon1);
    var a = Math.sin(dLat/2)*Math.sin(dLat/2)
          + Math.cos(toRad(lat1))*Math.cos(toRad(lat2))*Math.sin(dLon/2)*Math.sin(dLon/2);
    return 2 * R * Math.asin(Math.sqrt(a));
  }

  function nearestStation(latlng) {
    var best = null, bestDist = Infinity;
    allStations.forEach(function(s) {
      var d = haversineDist(latlng.lat, latlng.lng, s.lat, s.lon);
      if (d < bestDist) { best = s; bestDist = d; }
    });
    return bestDist <= 500 ? best : null;
  }

  function snapMarker(marker, inputId) {
    var station = nearestStation(marker.getLatLng());
    if (!station) {
      document.getElementById('results').innerHTML =
        '<p class="msg-error">No station nearby &mdash; try dragging closer to a dot</p>';
      hideSortRow(); hideShareRow(); clearRouteLines();
      document.getElementById('disruption-banners').innerHTML = '';
      return;
    }
    marker.setLatLng([station.lat, station.lon]);
    marker.setTooltipContent(station.name);
    document.getElementById(inputId).value = station.name;
    if (document.getElementById('from').value.trim() &&
        document.getElementById('to').value.trim()) search();
  }

  originMarker.on('dragend', function() { snapMarker(originMarker, 'from'); });
  destMarker.on('dragend',   function() { snapMarker(destMarker,   'to');   });

  // ── Station dots ───────────────────────────────────────────────────────────
  fetch('/stations').then(function(r) { return r.json(); }).then(function(stations) {
    allStations = stations;
    stations.forEach(function(s) {
      var m = L.circleMarker([s.lat, s.lon], {
        radius: 6, color: '#fff', weight: 1.5,
        fillColor: s.colour, fillOpacity: 0.9
      }).addTo(map);
      m.bindTooltip(s.name, { permanent: false, direction: 'top', className: 'pin-tip' });
      m.on('click', function() { fillInput(s); });
      stationMarkers[s.name] = m;
    });
  });

  function fillInput(s) {
    var fromEl = document.getElementById('from'), toEl = document.getElementById('to');
    if (!fromEl.value.trim()) {
      fromEl.value = s.name;
      originMarker.setLatLng([s.lat, s.lon]); originMarker.setTooltipContent(s.name);
    } else {
      toEl.value = s.name;
      destMarker.setLatLng([s.lat, s.lon]); destMarker.setTooltipContent(s.name);
    }
    if (fromEl.value.trim() && toEl.value.trim()) search();
  }

  // ── Autocomplete with line-colour dots ─────────────────────────────────────
  function setupAutocomplete(inputId, listId, marker) {
    var input = document.getElementById(inputId);
    var list  = document.getElementById(listId);
    var activeIdx = -1;

    function getItems() { return list.querySelectorAll('.ac-item'); }
    function closeList() { list.style.display = 'none'; list.innerHTML = ''; activeIdx = -1; }

    function selectStation(s) {
      input.value = s.name; closeList();
      marker.setLatLng([s.lat, s.lon]); marker.setTooltipContent(s.name);
      if (document.getElementById('from').value.trim() &&
          document.getElementById('to').value.trim()) search();
    }

    input.addEventListener('input', function() {
      var val = input.value.trim(); list.innerHTML = ''; activeIdx = -1;
      if (!val) { list.style.display = 'none'; return; }
      var lc = val.toLowerCase();
      var matches = allStations
        .filter(function(s) { return s.name.toLowerCase().includes(lc); })
        .slice(0, 8);
      if (!matches.length) { list.style.display = 'none'; return; }
      marker.setLatLng([matches[0].lat, matches[0].lon]);
      marker.setTooltipContent(matches[0].name);
      matches.forEach(function(s) {
        var item = document.createElement('div');
        item.className = 'ac-item';
        item.innerHTML = '<span class="ac-dot" style="background:' + s.colour + '"></span>'
          + esc(s.name);
        item.addEventListener('mousedown', function(e) { e.preventDefault(); selectStation(s); });
        list.appendChild(item);
      });
      list.style.display = 'block';
    });

    input.addEventListener('keydown', function(e) {
      var items = getItems();
      if (e.key === 'ArrowDown') {
        e.preventDefault(); activeIdx = Math.min(activeIdx + 1, items.length - 1);
        items.forEach(function(el, i) { el.classList.toggle('ac-active', i === activeIdx); });
      } else if (e.key === 'ArrowUp') {
        e.preventDefault(); activeIdx = Math.max(activeIdx - 1, 0);
        items.forEach(function(el, i) { el.classList.toggle('ac-active', i === activeIdx); });
      } else if (e.key === 'Enter') {
        if (activeIdx >= 0 && items[activeIdx]) {
          e.preventDefault();
          var name = items[activeIdx].querySelector('.ac-item') ?
            items[activeIdx].textContent.trim() :
            items[activeIdx].textContent.trim();
          var s = allStations.find(function(s) { return s.name === name; });
          if (s) { selectStation(s); } else { closeList(); search(); }
        } else { closeList(); search(); }
      } else if (e.key === 'Escape') { closeList(); }
    });

    input.addEventListener('blur', function() { setTimeout(closeList, 150); });
  }

  setupAutocomplete('from', 'ac-from', originMarker);
  setupAutocomplete('to',   'ac-to',   destMarker);

  // ── Disruption banners ─────────────────────────────────────────────────────
  fetch('/disruptions').then(function(r) { return r.json(); }).then(function(d) {
    allDisruptions = d;
  });

  function renderDisruptionBanners(legs) {
    var lineNames = {};
    legs.forEach(function(leg) { lineNames[leg.line.replace(' Line', '')] = true; });
    var relevant = allDisruptions.filter(function(d) {
      return Object.keys(lineNames).some(function(n) {
        return d.name.toLowerCase().includes(n.toLowerCase()) ||
               n.toLowerCase().includes(d.name.toLowerCase());
      });
    });
    var el = document.getElementById('disruption-banners');
    el.innerHTML = relevant.map(function(d) {
      var minor = d.severity >= 7;
      return '<div class="disruption-banner' + (minor ? ' minor' : '') + '">'
        + '<span class="disruption-icon">' + (minor ? '&#9888;' : '&#128683;') + '</span>'
        + '<div><strong>' + esc(d.name) + ': ' + esc(d.description) + '</strong>'
        + (d.reason ? '<br><span style="opacity:.8;font-size:.83rem">' + esc(d.reason) + '</span>' : '')
        + '</div></div>';
    }).join('');
  }

  // ── Last tube times ────────────────────────────────────────────────────────
  var lastServiceMap = {
    'Bakerloo':           { time: '00:30', nightTube: false },
    'Central':            { time: '00:30', nightTube: true  },
    'Circle':             { time: '00:20', nightTube: false },
    'District':           { time: '00:30', nightTube: false },
    'Hammersmith & City': { time: '00:15', nightTube: false },
    'Jubilee':            { time: '00:30', nightTube: true  },
    'Metropolitan':       { time: '23:45', nightTube: false },
    'Northern':           { time: '00:25', nightTube: true  },
    'Piccadilly':         { time: '00:30', nightTube: true  },
    'Victoria':           { time: '00:15', nightTube: true  },
    'Waterloo & City':    { time: '21:30', nightTube: false },
    'Elizabeth':          { time: '00:05', nightTube: false },
    'DLR':                { time: '00:20', nightTube: false },
    'London Overground':  { time: '00:30', nightTube: false }
  };

  function lastTubeHtml(legs) {
    var now = new Date(), hour = now.getHours();
    var isFriSat = (now.getDay() === 5 || now.getDay() === 6);
    var seen = {}, html = '';
    legs.forEach(function(leg) {
      var key = leg.line.replace(' Line', '');
      if (seen[key]) return; seen[key] = true;
      var info = lastServiceMap[key]; if (!info) return;
      if (isFriSat && info.nightTube) {
        html += '<span class="lt-badge">Night Tube: ' + esc(key) + '</span>'; return;
      }
      var parts = info.time.split(':');
      var lh = parseInt(parts[0], 10), lm = parseInt(parts[1], 10);
      var lastMins = (lh < 5 ? lh + 24 : lh) * 60 + lm;
      var nowMins  = (hour < 5 ? hour + 24 : hour) * 60 + now.getMinutes();
      var diff = lastMins - nowMins;
      var cls, label;
      if (diff > 60)      { cls='lt-badge';      label='Last '+esc(key)+' ~'+info.time; }
      else if (diff > 0)  { cls='lt-badge warn'; label='&#9201; Last '+esc(key)+' in '+diff+' min'; }
      else                { cls='lt-badge gone'; label='&#10006; Last '+esc(key)+' departed'; }
      html += '<span class="' + cls + '">' + label + '</span>';
    });
    return html
      ? '<div class="last-tube-row"><span class="lt-label">Last service</span>' + html + '</div>'
      : '';
  }

  // ── Arrival time ───────────────────────────────────────────────────────────
  function departBadge(durationMins) {
    var val = document.getElementById('arrive-by').value; if (!val) return '';
    var parts = val.split(':'), h = parseInt(parts[0], 10), m = parseInt(parts[1], 10);
    var dep = h * 60 + m - durationMins; if (dep < 0) dep += 1440;
    var dh = String(Math.floor(dep/60)%24).padStart(2,'0');
    var dm = String(dep%60).padStart(2,'0');
    return '<span class="badge badge-leave">Leave by ' + dh + ':' + dm + '</span>';
  }

  // ── Share / copy ───────────────────────────────────────────────────────────
  function copyLink() {
    navigator.clipboard.writeText(window.location.href).then(function() {
      var el = document.getElementById('copy-confirm');
      el.style.display = 'inline'; setTimeout(function() { el.style.display = 'none'; }, 2200);
    });
  }

  // ── Route polylines with draw animation ───────────────────────────────────
  function clearRouteLines() {
    routePolylines.forEach(function(pl) { map.removeLayer(pl); });
    routePolylines = [];
  }

  function animatePath(pl) {
    setTimeout(function() {
      try {
        var p = pl._path; if (!p || !p.getTotalLength) return;
        var len = p.getTotalLength();
        p.style.strokeDasharray  = len + ' ' + len;
        p.style.strokeDashoffset = len;
        p.getBoundingClientRect(); // force reflow
        p.style.transition = 'stroke-dashoffset 1.4s cubic-bezier(0.4,0,0.2,1)';
        p.style.strokeDashoffset = '0';
      } catch(e) {}
    }, 60);
  }

  function drawRoute(route) {
    clearRouteLines();
    var all = [];
    route.legs.forEach(function(leg) {
      var coords = leg.stations
        .map(function(n) { var m = stationMarkers[n]; return m ? m.getLatLng() : null; })
        .filter(Boolean);
      if (coords.length < 2) return;
      all = all.concat(coords);
      var pl = L.polyline(coords, {
        color: leg.colour, weight: 6, opacity: 0.92, lineCap: 'round', lineJoin: 'round'
      }).addTo(map);
      routePolylines.push(pl);
      animatePath(pl);
    });
    if (all.length > 1) map.fitBounds(L.latLngBounds(all), { padding: [50, 50] });
  }

  // ── Search ─────────────────────────────────────────────────────────────────
  var currentRoutes   = [];
  var currentSortMode = 'duration';

  async function search() {
    var from = document.getElementById('from').value.trim();
    var to   = document.getElementById('to').value.trim();
    var out  = document.getElementById('results');

    if (!from || !to) {
      out.innerHTML = '<p class="msg-error">Please enter both a start and end station.</p>';
      hideSortRow(); hideShareRow(); clearRouteLines();
      document.getElementById('disruption-banners').innerHTML = ''; return;
    }

    out.innerHTML = '<p class="msg-info">Finding routes&hellip;</p>';
    hideSortRow(); hideShareRow();

    try {
      var resp = await fetch('/route?from=' + encodeURIComponent(from) + '&to=' + encodeURIComponent(to));
      var data = await resp.json();

      if (data.error) {
        out.innerHTML = '<p class="msg-error">' + esc(data.error) + '</p>';
        clearRouteLines(); document.getElementById('disruption-banners').innerHTML = ''; return;
      }

      history.pushState({}, '', '/?from=' + encodeURIComponent(from) + '&to=' + encodeURIComponent(to));
      currentRoutes = data.routes; currentSortMode = 'duration';
      updateSortButtons(); showSortRow(); showShareRow();
      renderRoutes();

    } catch(e) {
      out.innerHTML = '<p class="msg-error">Could not reach the server.</p>';
    }
  }

  function setSortMode(mode) { currentSortMode = mode; updateSortButtons(); renderRoutes(); }

  function renderRoutes() {
    var sorted = currentRoutes.slice().sort(function(a, b) {
      return currentSortMode === 'changes'
        ? (a.changes !== b.changes ? a.changes - b.changes : a.duration - b.duration)
        : a.duration - b.duration;
    });

    if (sorted.length > 0) {
      drawRoute(sorted[0]);
      var allLegs = [];
      sorted.forEach(function(r) { allLegs = allLegs.concat(r.legs); });
      renderDisruptionBanners(allLegs);
    }

    document.getElementById('results').innerHTML = sorted.map(function(r, i) {
      var accent = r.legs.length > 0 ? r.legs[0].colour : '#E32017';
      var legs = r.legs.map(function(leg) {
        return '<div class="leg">'
          + '<span class="leg-line-dot" style="background:' + leg.colour + ';border-color:' + leg.colour + '40"></span>'
          + '<span class="leg-text">' + esc(leg.from) + ' &rarr; ' + esc(leg.to)
          + ' <span class="leg-meta">via ' + esc(leg.line) + ' &middot; ' + leg.duration + ' min</span></span>'
          + '</div>';
      }).join('');

      return '<div class="route-card" style="--card-accent:' + accent + '">'
        + '<div class="route-header">'
        + '<span class="route-num">Route ' + (i + 1) + '</span>'
        + '<span class="badge badge-time">' + r.duration + ' min</span>'
        + '<span class="badge badge-chg">' + r.changes + ' change' + (r.changes === 1 ? '' : 's') + '</span>'
        + departBadge(r.duration)
        + '</div>'
        + '<div class="legs">' + legs + '</div>'
        + lastTubeHtml(r.legs)
        + '</div>';
    }).join('');
  }

  function updateSortButtons() {
    document.getElementById('btn-fastest').classList.toggle('active', currentSortMode === 'duration');
    document.getElementById('btn-changes').classList.toggle('active', currentSortMode === 'changes');
  }

  function showSortRow()  { document.getElementById('sort-row').style.display  = 'flex'; }
  function hideSortRow()  { document.getElementById('sort-row').style.display  = 'none'; }
  function showShareRow() { document.getElementById('share-row').style.display = 'flex'; }
  function hideShareRow() { document.getElementById('share-row').style.display = 'none'; }

  function esc(str) {
    return String(str)
      .replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;').replace(/"/g,'&quot;');
  }

  // ── Auto-search from shareable URL ────────────────────────────────────────
  (function() {
    var p = new URLSearchParams(window.location.search);
    var f = p.get('from'), t = p.get('to');
    if (f) document.getElementById('from').value = f;
    if (t) document.getElementById('to').value   = t;
    if (f && t) search();
  })();
</script>
</body>
</html>
""".trimIndent()
