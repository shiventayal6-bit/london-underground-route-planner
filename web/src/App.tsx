import {
  AnimatePresence,
  domAnimation,
  LazyMotion,
  m as motion,
  useReducedMotion,
} from "framer-motion";
import * as Dialog from "@radix-ui/react-dialog";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { lazy, Suspense, useCallback, useEffect, useMemo, useRef, useState } from "react";
import type { CSSProperties, FormEvent, KeyboardEvent } from "react";
import { api, lineStatusEventSchema, type Journey, type Line, type Station } from "./api/client";
import { formatDuration, formatSnapshotTime } from "./lib/format";

const MapView = lazy(() => import("./components/MapView"));
const EMPTY_STATIONS: Station[] = [];
const EMPTY_LINES: Line[] = [];
type Target = "from" | "to";
type Mode = "pareto" | "alternatives";
type ThemeSetting = "system" | "dark" | "light";
type RecentPair = { from: string; to: string };

const parseTheme = (): ThemeSetting => {
  const value = localStorage.getItem("tube-theme");
  return value === "dark" || value === "light" ? value : "system";
};
const getUrlState = () => {
  const params = new URLSearchParams(location.search);
  return {
    from: params.get("from") ?? "",
    to: params.get("to") ?? "",
    mode: params.get("mode") === "alternatives" ? ("alternatives" as const) : ("pareto" as const),
    k: Math.min(10, Math.max(1, Number(params.get("k")) || 3)),
    avoidLines: (params.get("avoidLines") ?? "").split(",").filter(Boolean),
    penalty: Math.min(1800, Math.max(0, Number(params.get("interchangePenalty")) || 180)),
  };
};
const readRecent = (): RecentPair[] => {
  try {
    const value: unknown = JSON.parse(localStorage.getItem("tube-recents") ?? "[]");
    return Array.isArray(value)
      ? value
          .filter(
            (item): item is RecentPair =>
              typeof item === "object" &&
              item !== null &&
              "from" in item &&
              "to" in item &&
              typeof item.from === "string" &&
              typeof item.to === "string",
          )
          .slice(0, 4)
      : [];
  } catch {
    return [];
  }
};

function LineDots({ lines, limit = 4 }: { lines: Station["lines"]; limit?: number }) {
  return (
    <span className="line-dots" aria-label={lines.map((line) => line.name).join(", ")}>
      {lines.slice(0, limit).map((line) => (
        <i key={line.id} title={line.name} style={{ "--line": line.colour } as CSSProperties} />
      ))}
      {lines.length > limit && <small>+{lines.length - limit}</small>}
    </span>
  );
}

function StationPicker({
  target,
  selected,
  onSelect,
  onActivate,
  onInput,
}: {
  target: Target;
  selected: Station | undefined;
  onSelect: (station: Station) => void;
  onActivate: (target: Target) => void;
  onInput: () => void;
}) {
  const [draft, setDraft] = useState<{ stationId: string | null; value: string } | null>(null);
  const value = draft?.stationId === (selected?.id ?? null) ? draft.value : (selected?.name ?? "");
  const [focused, setFocused] = useState(false);
  const [highlighted, setHighlighted] = useState(0);
  const inputRef = useRef<HTMLInputElement>(null);
  const suggestions = useQuery({
    queryKey: ["station-search", value.trim()],
    queryFn: ({ signal }) => api.search(value.trim(), signal),
    enabled: focused && value.trim().length > 0 && value !== selected?.name,
  });
  const items = suggestions.data ?? [];

  const choose = (station: Station) => {
    onSelect(station);
    setDraft({ stationId: station.id, value: station.name });
    setFocused(false);
    inputRef.current?.blur();
  };
  const onKeyDown = (event: KeyboardEvent<HTMLInputElement>) => {
    if (event.key === "ArrowDown" && items.length) {
      event.preventDefault();
      setHighlighted((index) => (index + 1) % items.length);
    } else if (event.key === "ArrowUp" && items.length) {
      event.preventDefault();
      setHighlighted((index) => (index - 1 + items.length) % items.length);
    } else if (
      event.key === "Enter" &&
      items[Math.min(highlighted, Math.max(0, items.length - 1))]
    ) {
      event.preventDefault();
      const station = items[Math.min(highlighted, Math.max(0, items.length - 1))];
      if (station) choose(station);
    } else if (event.key === "Escape") {
      setFocused(false);
      inputRef.current?.blur();
    }
  };

  return (
    <div className={`station-picker ${focused ? "is-focused" : ""}`}>
      <span className={`station-marker ${target}`} aria-hidden="true">
        {target === "from" ? "A" : "B"}
      </span>
      <label className="picker-label" htmlFor={`${target}-station`}>
        {target === "from" ? "From" : "To"}
      </label>
      <input
        ref={inputRef}
        id={`${target}-station`}
        role="combobox"
        aria-autocomplete="list"
        aria-expanded={focused && items.length > 0}
        aria-controls={`${target}-station-options`}
        aria-activedescendant={
          items[Math.min(highlighted, Math.max(0, items.length - 1))]
            ? `${target}-option-${items[Math.min(highlighted, Math.max(0, items.length - 1))]?.id}`
            : undefined
        }
        placeholder={target === "from" ? "Choose a starting station" : "Choose a destination"}
        value={value}
        autoComplete="off"
        onFocus={() => {
          setFocused(true);
          onActivate(target);
        }}
        onBlur={() => window.setTimeout(() => setFocused(false), 140)}
        onChange={(event) => {
          setDraft({ stationId: selected?.id ?? null, value: event.target.value });
          if (event.target.value !== selected?.name) onInput();
          setFocused(true);
        }}
        onKeyDown={onKeyDown}
      />
      {selected && !focused && <LineDots lines={selected.lines} />}
      {focused && value.trim() && (
        <div className="suggestions" role="listbox" id={`${target}-station-options`}>
          {suggestions.isFetching && <div className="suggestion-note">Searching stations…</div>}
          {suggestions.isError && (
            <div className="suggestion-note">Station search is unavailable.</div>
          )}
          {!suggestions.isFetching && !suggestions.isError && items.length === 0 && (
            <div className="suggestion-note">No matching stations</div>
          )}
          {items.map((station, index) => (
            <button
              type="button"
              role="option"
              aria-selected={index === highlighted}
              id={`${target}-option-${station.id}`}
              key={station.id}
              className="suggestion-row"
              onMouseDown={(event) => event.preventDefault()}
              onMouseEnter={() => setHighlighted(index)}
              onClick={() => choose(station)}
            >
              <span className="suggestion-name">
                {station.name}
                <small>{station.lines.length > 1 ? "Interchange" : "Station"}</small>
              </span>
              <LineDots lines={station.lines} />
            </button>
          ))}
        </div>
      )}
    </div>
  );
}

function CommandPalette({
  open,
  onOpenChange,
  initialTarget,
  onChoose,
}: {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  initialTarget: Target;
  onChoose: (target: Target, station: Station) => void;
}) {
  const [query, setQuery] = useState("");
  const [target, setTarget] = useState<Target>(initialTarget);
  const [activeIndex, setActiveIndex] = useState(0);
  const result = useQuery({
    queryKey: ["station-search", query.trim()],
    queryFn: ({ signal }) => api.search(query.trim(), signal),
    enabled: open && query.trim().length > 0,
  });
  const stations = result.data ?? EMPTY_STATIONS;
  const choose = (station: Station) => {
    onChoose(target, station);
    setQuery("");
    setActiveIndex(0);
    onOpenChange(false);
  };

  return (
    <Dialog.Root open={open} onOpenChange={onOpenChange}>
      <Dialog.Portal>
        <Dialog.Overlay className="command-overlay" />
        <Dialog.Content className="command-dialog">
          <div className="command-heading">
            <span>
              <Dialog.Title>Jump to a station</Dialog.Title>
              <Dialog.Description>Set a station in your active journey field.</Dialog.Description>
            </span>
            <kbd>ESC</kbd>
          </div>
          <input
            className="command-input"
            autoFocus
            role="combobox"
            aria-label="Search all stations"
            aria-expanded={stations.length > 0}
            aria-controls="command-stations"
            value={query}
            placeholder="Search stations…"
            onChange={(event) => {
              setQuery(event.target.value);
              setActiveIndex(0);
            }}
            onKeyDown={(event) => {
              if (event.key === "ArrowDown" && stations.length) {
                event.preventDefault();
                setActiveIndex((index) => (index + 1) % stations.length);
              }
              if (event.key === "ArrowUp" && stations.length) {
                event.preventDefault();
                setActiveIndex((index) => (index - 1 + stations.length) % stations.length);
              }
              if (event.key === "Enter" && stations[activeIndex]) {
                event.preventDefault();
                const station = stations[activeIndex];
                if (station) choose(station);
              }
            }}
          />
          <div className="command-target" role="group" aria-label="Station field">
            <button
              type="button"
              className={target === "from" ? "active" : ""}
              onClick={() => setTarget("from")}
            >
              A <span>Origin</span>
            </button>
            <button
              type="button"
              className={target === "to" ? "active" : ""}
              onClick={() => setTarget("to")}
            >
              B <span>Destination</span>
            </button>
          </div>
          <div className="command-results" id="command-stations" role="listbox">
            {result.isFetching && <p className="suggestion-note">Searching stations…</p>}
            {result.isError && <p className="suggestion-note">Station search is unavailable.</p>}
            {query.trim() && !result.isFetching && stations.length === 0 && !result.isError && (
              <p className="suggestion-note">No matching stations</p>
            )}
            {stations.map((station, index) => (
              <button
                type="button"
                role="option"
                aria-selected={index === activeIndex}
                key={station.id}
                onMouseEnter={() => setActiveIndex(index)}
                onClick={() => choose(station)}
              >
                <span>
                  {station.name}
                  <small>{station.lines.map((line) => line.name).join(" · ")}</small>
                </span>
                <LineDots lines={station.lines} />
              </button>
            ))}
          </div>
          <div className="command-foot">
            <span>
              <kbd>↑</kbd>
              <kbd>↓</kbd> Navigate
            </span>
            <span>
              <kbd>↵</kbd> Select
            </span>
            <span>
              <kbd>ESC</kbd> Close
            </span>
          </div>
        </Dialog.Content>
      </Dialog.Portal>
    </Dialog.Root>
  );
}

function JourneyCard({
  journey,
  index,
  selected,
  stations,
  onClick,
  reduceMotion,
}: {
  journey: Journey;
  index: number;
  selected: boolean;
  stations: Map<string, Station>;
  onClick: () => void;
  reduceMotion: boolean | null;
}) {
  const [expanded, setExpanded] = useState(false);
  const routeNames = journey.stationIds
    .map((id) => stations.get(id)?.name)
    .filter((name): name is string => Boolean(name));
  const intermediateStops = Math.max(0, journey.stationIds.length - journey.legs.length - 1);
  return (
    <motion.article
      initial={reduceMotion ? false : { opacity: 0, y: 10 }}
      animate={{ opacity: 1, y: 0 }}
      transition={{
        duration: reduceMotion ? 0 : 0.22,
        delay: reduceMotion ? 0 : Math.min(index * 0.04, 0.18),
      }}
      className={`journey-card ${selected ? "selected" : ""}`}
    >
      <button className="journey-main" type="button" onClick={onClick} aria-pressed={selected}>
        <span className="journey-heading">
          <span className="journey-label">{journey.label || `Route ${index + 1}`}</span>
          {index === 0 && <span className="recommended-tag">Recommended</span>}
        </span>
        <span className="journey-time-row">
          <strong>{formatDuration(journey.totalSeconds)}</strong>
          <span className="journey-changes">
            {journey.interchanges === 0
              ? "Direct"
              : `${journey.interchanges} ${journey.interchanges === 1 ? "change" : "changes"}`}
          </span>
        </span>
        <span
          className="leg-timeline"
          aria-label={journey.legs.map((leg) => leg.lineName).join(" then ")}
        >
          {journey.legs.map((leg, legIndex) => (
            <span className="leg-entry" key={`${leg.lineId}-${legIndex}`}>
              {legIndex > 0 && (
                <span className="transfer-marker">
                  <i /> Change at {journey.legs[legIndex - 1]?.stations.at(-1) ?? "interchange"}
                </span>
              )}
              <span className="leg-step">
                <span className="leg-track">
                  <i className="leg-dot" style={{ "--line": leg.colour } as CSSProperties} />
                  <i className="leg-segment" style={{ "--line": leg.colour } as CSSProperties} />
                </span>
                <span className="leg-info">
                  <strong className="leg-line">{leg.lineName}</strong>
                  <small>
                    {leg.stationIds.length} stations <i>·</i> {formatDuration(leg.runSeconds)}
                  </small>
                </span>
              </span>
            </span>
          ))}
        </span>
        <span className="journey-stops">
          {journey.stationIds.length} stations <span>·</span> {formatDuration(journey.totalSeconds)}
          <span className="chevron">{selected ? "⌄" : "›"}</span>
        </span>
      </button>
      {selected && (
        <div className="journey-details">
          <div className="trip-endpoints">
            <span>{routeNames[0] ?? "Origin"}</span>
            <span className="route-line" />
            <span>{routeNames.at(-1) ?? "Destination"}</span>
          </div>
          {intermediateStops > 0 && (
            <button
              className="text-action"
              type="button"
              onClick={() => setExpanded((open) => !open)}
            >
              {expanded ? "Hide" : "Show"} {intermediateStops} intermediate{" "}
              {intermediateStops === 1 ? "stop" : "stops"}
            </button>
          )}
          {expanded && (
            <ol className="stop-list">
              {routeNames.slice(1, -1).map((name, stopIndex) => (
                <li key={`${name}-${stopIndex}`}>{name}</li>
              ))}
            </ol>
          )}
          <div className="card-footnote">
            Times include a{" "}
            {journey.legs.reduce((total, leg) => total + leg.transferPenaltySeconds, 0) > 0
              ? "transfer allowance"
              : "no transfer allowance"}
            .
          </div>
        </div>
      )}
    </motion.article>
  );
}

function StatusBoard({ lines }: { lines: Line[] }) {
  const sorted = [...lines].sort((a, b) => a.name.localeCompare(b.name));
  const statusAvailable = sorted.some(
    (line) => line.severity !== undefined && line.severity !== null,
  );
  return (
    <details className="status-board" open>
      <summary>
        <span className="status-heading">Line status</span>
        <span className={`status-live ${statusAvailable ? "" : "status-unavailable"}`}>
          <i /> {statusAvailable ? "Live" : "Unavailable"}
        </span>
      </summary>
      <div className="status-grid">
        {sorted.map((line) => {
          const disrupted =
            line.severity !== undefined && line.severity !== null && line.severity !== 10;
          return (
            <div className="status-line" key={line.id} title={line.reason || line.status}>
              <i className="status-colour" style={{ "--line": line.colour } as CSSProperties} />
              <span>{line.name}</span>
              <b className={disrupted ? "disrupted" : ""}>
                {disrupted ? "Disrupted" : line.status}
              </b>
            </div>
          );
        })}
        {lines.length === 0 && <p className="subtle small">Line status is loading…</p>}
      </div>
    </details>
  );
}

function App() {
  const queryClient = useQueryClient();
  const reduceMotion = useReducedMotion();
  const [initial] = useState(() => getUrlState());
  const [fromId, setFromId] = useState(initial.from);
  const [toId, setToId] = useState(initial.to);
  const [mode, setMode] = useState<Mode>(initial.mode);
  const [k, setK] = useState(initial.k);
  const [avoidLines, setAvoidLines] = useState(initial.avoidLines);
  const [penalty, setPenalty] = useState(initial.penalty);
  const [activeTarget, setActiveTarget] = useState<Target>("from");
  const [themeSetting, setThemeSetting] = useState<ThemeSetting>(parseTheme);
  const [paletteOpen, setPaletteOpen] = useState(false);
  const [systemDark, setSystemDark] = useState(
    () => matchMedia("(prefers-color-scheme: dark)").matches,
  );
  const [recents, setRecents] = useState(readRecent);
  const [expandedOptions, setExpandedOptions] = useState(false);
  const [underTheHood, setUnderTheHood] = useState(false);
  const [sheetExpanded, setSheetExpanded] = useState(false);
  const [selectedIndex, setSelectedIndex] = useState(0);
  const [mapReady, setMapReady] = useState(false);

  const stationsQuery = useQuery({
    queryKey: ["stations"],
    queryFn: ({ signal }) => api.stations(signal),
  });
  const linesQuery = useQuery({ queryKey: ["lines"], queryFn: ({ signal }) => api.lines(signal) });
  const metaQuery = useQuery({ queryKey: ["meta"], queryFn: ({ signal }) => api.meta(signal) });
  const stations = stationsQuery.data ?? EMPTY_STATIONS;
  const lines = linesQuery.data ?? EMPTY_LINES;
  const stationById = useMemo(
    () => new Map(stations.map((station) => [station.id, station])),
    [stations],
  );
  const origin = stationById.get(fromId);
  const destination = stationById.get(toId);
  const resolvedTheme: "dark" | "light" =
    themeSetting === "system" ? (systemDark ? "dark" : "light") : themeSetting;
  const journeyQuery = useQuery({
    queryKey: ["journeys", fromId, toId, mode, k, [...avoidLines].sort().join(","), penalty],
    queryFn: ({ signal }) =>
      api.journeys(
        { from: fromId, to: toId, mode, k, avoidLines, interchangePenalty: penalty },
        signal,
      ),
    enabled: Boolean(fromId && toId && fromId !== toId),
  });
  const response = journeyQuery.data;
  const selectedJourney = response?.journeys[selectedIndex] ?? response?.journeys[0];
  const selectedLineNames = useMemo(
    () => new Set(selectedJourney?.legs.map((leg) => leg.lineName) ?? []),
    [selectedJourney],
  );
  const disruptedSelectedLines = lines.filter(
    (line) =>
      selectedLineNames.has(line.name) &&
      line.severity !== undefined &&
      line.severity !== null &&
      line.severity !== 10,
  );

  useEffect(() => {
    const media = matchMedia("(prefers-color-scheme: dark)");
    const update = () => setSystemDark(media.matches);
    media.addEventListener("change", update);
    return () => media.removeEventListener("change", update);
  }, []);

  useEffect(() => {
    const activateMap = () => setMapReady(true);
    const requestIdle = Reflect.get(window, "requestIdleCallback") as
      ((callback: IdleRequestCallback, options?: IdleRequestOptions) => number) | undefined;
    const cancelIdle = Reflect.get(window, "cancelIdleCallback") as
      ((id: number) => void) | undefined;
    if (requestIdle) {
      const callbackId = requestIdle.call(window, activateMap, { timeout: 1_500 });
      return () => cancelIdle?.call(window, callbackId);
    }
    const timeoutId = window.setTimeout(activateMap, 250);
    return () => window.clearTimeout(timeoutId);
  }, []);

  useEffect(() => {
    const params = new URLSearchParams();
    if (fromId) params.set("from", fromId);
    if (toId) params.set("to", toId);
    if (mode !== "pareto") params.set("mode", mode);
    if (k !== 3) params.set("k", String(k));
    if (avoidLines.length) params.set("avoidLines", [...avoidLines].sort().join(","));
    if (penalty !== 180) params.set("interchangePenalty", String(penalty));
    const query = params.toString();
    history.replaceState(null, "", query ? `${location.pathname}?${query}` : location.pathname);
  }, [fromId, toId, mode, k, avoidLines, penalty]);

  const rememberPair = useCallback(
    (from: string, to: string) => {
      const next = [
        { from, to },
        ...recents.filter((item) => item.from !== from || item.to !== to),
      ].slice(0, 4);
      setRecents(next);
      localStorage.setItem("tube-recents", JSON.stringify(next));
    },
    [recents],
  );

  useEffect(() => {
    const events = new EventSource("/api/v1/status/stream");
    events.addEventListener("line-status", (event) => {
      try {
        const parsed: unknown = JSON.parse((event as MessageEvent<string>).data);
        const status = lineStatusEventSchema.safeParse(parsed);
        if (status.success) {
          queryClient.setQueryData<Line[]>(["lines"], status.data);
          void queryClient.invalidateQueries({ queryKey: ["journeys"] });
        }
      } catch {
        /* A malformed event does not replace the last valid status snapshot. */
      }
    });
    return () => events.close();
  }, [queryClient]);

  useEffect(() => {
    const handleShortcut = (event: globalThis.KeyboardEvent) => {
      if ((event.metaKey || event.ctrlKey) && event.key.toLowerCase() === "k") {
        event.preventDefault();
        setPaletteOpen(true);
      }
    };
    window.addEventListener("keydown", handleShortcut);
    return () => window.removeEventListener("keydown", handleShortcut);
  }, []);

  useEffect(() => {
    document.documentElement.dataset.theme = resolvedTheme;
  }, [resolvedTheme]);

  const chooseStation = useCallback(
    (target: Target, station: Station) => {
      if (target === "from") {
        setFromId(station.id);
        setActiveTarget("to");
        if (toId && toId !== station.id) rememberPair(station.id, toId);
      } else {
        setToId(station.id);
        if (fromId && fromId !== station.id) rememberPair(fromId, station.id);
      }
      setSelectedIndex(0);
      setSheetExpanded(true);
    },
    [fromId, toId, rememberPair],
  );
  const chooseFromMap = (station: Station) => chooseStation(activeTarget, station);
  const moveStation = (target: Target, station: Station) => {
    if (target === "from") setFromId(station.id);
    else setToId(station.id);
  };
  const swap = () => {
    setFromId(toId);
    setToId(fromId);
    setActiveTarget("from");
    setSelectedIndex(0);
  };
  const pickRecent = (pair: RecentPair) => {
    setFromId(pair.from);
    setToId(pair.to);
    setSelectedIndex(0);
  };
  const onSubmit = (event: FormEvent) => {
    event.preventDefault();
    if (fromId && toId && fromId !== toId) {
      rememberPair(fromId, toId);
      setSheetExpanded(true);
    }
  };
  const rotateTheme = () => {
    const choices: ThemeSetting[] = ["system", "dark", "light"];
    const next = choices[(choices.indexOf(themeSetting) + 1) % choices.length] ?? "system";
    setThemeSetting(next);
    if (next === "system") localStorage.removeItem("tube-theme");
    else localStorage.setItem("tube-theme", next);
  };
  const toggleAvoidLine = (lineId: string) => {
    setAvoidLines((current) =>
      current.includes(lineId) ? current.filter((id) => id !== lineId) : [...current, lineId],
    );
  };
  const mapElement = mapReady ? (
    <Suspense
      fallback={
        <div className="map-loading">
          <span className="pulse-dot" /> Loading map
        </div>
      }
    >
      <MapView
        stations={stations}
        journey={selectedJourney}
        from={origin}
        to={destination}
        theme={resolvedTheme}
        onChooseStation={chooseFromMap}
        onMoveStation={moveStation}
      />
    </Suspense>
  ) : (
    <div className="map-loading">
      <span className="pulse-dot" /> Preparing London map
    </div>
  );

  return (
    <LazyMotion features={domAnimation}>
      <main className={`app-shell theme-${resolvedTheme}`}>
        <div className="map-underlay">{mapElement}</div>
        <section
          className={`planner-panel ${sheetExpanded ? "sheet-expanded" : ""}`}
          aria-label="Journey planner"
        >
          <button
            className="sheet-handle"
            type="button"
            aria-label={sheetExpanded ? "Collapse planner" : "Expand planner"}
            onClick={() => setSheetExpanded((value) => !value)}
          >
            <span />
          </button>
          <header className="app-header">
            <a className="brand" href="/">
              <span className="brand-mark">
                <i />
                <i />
              </span>
              <span className="brand-copy">
                <strong>Underground</strong>
                <small>JOURNEY PLANNER</small>
              </span>
            </a>
            <div className="header-actions">
              <button
                className="icon-button theme-button"
                type="button"
                onClick={rotateTheme}
                title={`Theme: ${themeSetting}`}
                aria-label={`Theme setting ${themeSetting}; change theme`}
              >
                {themeSetting === "light" ? "☼" : themeSetting === "dark" ? "☾" : "◐"}
              </button>
              <span className="keyboard-hint">
                <kbd>⌘</kbd>
                <kbd>K</kbd>
              </span>
            </div>
          </header>

          {metaQuery.data?.stale && (
            <div className="stale-banner" role="status">
              <span className="signal-icon">◷</span>
              <span>
                <strong>Using saved Tube data</strong>
                <small>Snapshot from {formatSnapshotTime(metaQuery.data.snapshotAt)}</small>
              </span>
            </div>
          )}
          {stationsQuery.isError && (
            <div className="state-banner error-state" role="alert">
              <strong>We couldn’t connect to the planner.</strong>
              <span>{stationsQuery.error.message}</span>
              <button
                type="button"
                onClick={() => {
                  void stationsQuery.refetch();
                  void linesQuery.refetch();
                }}
              >
                Retry
              </button>
            </div>
          )}
          {stationsQuery.isLoading && (
            <div className="loading-strip">
              <span className="pulse-dot" /> Loading station data
            </div>
          )}
          {!stationsQuery.isLoading && !stationsQuery.isError && stations.length === 0 && (
            <div className="state-banner">No station network is available yet.</div>
          )}

          <form className="planner-form" onSubmit={onSubmit}>
            <div className="picker-stack">
              <StationPicker
                target="from"
                selected={origin}
                onActivate={setActiveTarget}
                onInput={() => setFromId("")}
                onSelect={(station) => chooseStation("from", station)}
              />
              <div className="picker-connector" />
              <StationPicker
                target="to"
                selected={destination}
                onActivate={setActiveTarget}
                onInput={() => setToId("")}
                onSelect={(station) => chooseStation("to", station)}
              />
              <button
                className="swap-button"
                type="button"
                onClick={swap}
                disabled={!fromId && !toId}
                aria-label="Swap origin and destination"
                title="Swap stations"
              >
                ⇅
              </button>
            </div>
            <div className="search-actions">
              <button
                className="primary-button"
                type="submit"
                disabled={!fromId || !toId || fromId === toId}
              >
                <span>Find journeys</span>
                <span aria-hidden="true">↗</span>
              </button>
              {origin && destination && origin.id === destination.id && (
                <span className="inline-validation">Choose two different stations.</span>
              )}
            </div>
          </form>

          {recents.length > 0 && (
            <div className="recent-row">
              <span>Recent</span>
              {recents.slice(0, 2).map((pair) => (
                <button
                  type="button"
                  key={`${pair.from}-${pair.to}`}
                  onClick={() => pickRecent(pair)}
                >
                  {stationById.get(pair.from)?.name ?? "Station"}
                  <i>→</i>
                  {stationById.get(pair.to)?.name ?? "Station"}
                </button>
              ))}
            </div>
          )}

          <div className="mode-row">
            <div className="mode-tabs" role="tablist" aria-label="Route mode">
              <button
                role="tab"
                aria-selected={mode === "pareto"}
                className={mode === "pareto" ? "active" : ""}
                type="button"
                onClick={() => {
                  setMode("pareto");
                  setSelectedIndex(0);
                }}
              >
                Trade-offs
              </button>
              <button
                role="tab"
                aria-selected={mode === "alternatives"}
                className={mode === "alternatives" ? "active" : ""}
                type="button"
                onClick={() => {
                  setMode("alternatives");
                  setSelectedIndex(0);
                }}
              >
                Alternatives
              </button>
            </div>
            {mode === "alternatives" && (
              <label className="k-select">
                Routes{" "}
                <select value={k} onChange={(event) => setK(Number(event.target.value))}>
                  {[3, 5, 10].map((amount) => (
                    <option key={amount} value={amount}>
                      {amount}
                    </option>
                  ))}
                </select>
              </label>
            )}
          </div>

          <button
            className="options-toggle"
            type="button"
            aria-expanded={expandedOptions}
            onClick={() => setExpandedOptions((value) => !value)}
          >
            <span>
              <span className="tune-icon">☷</span> Journey options
            </span>
            <span className="options-right">
              {avoidLines.length ? `${avoidLines.length} avoided` : ""}{" "}
              <b>{expandedOptions ? "−" : "+"}</b>
            </span>
          </button>
          <AnimatePresence initial={false}>
            {expandedOptions && (
              <motion.div
                className="options-panel"
                initial={{ height: 0, opacity: 0 }}
                animate={{ height: "auto", opacity: 1 }}
                exit={{ height: 0, opacity: 0 }}
                transition={{ duration: reduceMotion ? 0 : 0.2 }}
              >
                <div className="option-label-row">
                  <strong>Avoid lines</strong>
                  <span>Select any line to skip</span>
                </div>
                <div className="avoid-lines">
                  {lines.map((line) => (
                    <label
                      key={line.id}
                      className={avoidLines.includes(line.id) ? "avoid-selected" : ""}
                    >
                      <input
                        type="checkbox"
                        checked={avoidLines.includes(line.id)}
                        onChange={() => toggleAvoidLine(line.id)}
                      />
                      <i style={{ "--line": line.colour } as CSSProperties} />
                      {line.name}
                    </label>
                  ))}
                </div>
                <label className="penalty-control">
                  <span>
                    <strong>Interchange allowance</strong>
                    <small>Extra time per line change</small>
                  </span>
                  <span className="penalty-value">{Math.round(penalty / 60)} min</span>
                  <input
                    aria-label="Interchange allowance"
                    type="range"
                    min="0"
                    max="900"
                    step="60"
                    value={penalty}
                    onChange={(event) => setPenalty(Number(event.target.value))}
                  />
                </label>
              </motion.div>
            )}
          </AnimatePresence>

          <div className="section-divider" />
          <div className="results-heading">
            <div>
              <span className="eyebrow">YOUR ROUTES</span>
              <h1>
                {origin && destination
                  ? `${origin.name} to ${destination.name}`
                  : "Where are you going?"}
              </h1>
            </div>
            {response && (
              <span className="route-count">
                {response.journeys.length} {response.journeys.length === 1 ? "route" : "routes"}
              </span>
            )}
          </div>

          {origin && destination && origin.id !== destination.id && journeyQuery.isFetching && (
            <div className="route-loading" role="status">
              <span className="pulse-dot" /> Calculating routes
            </div>
          )}
          {journeyQuery.isError && (
            <div className="empty-card error-card" role="alert">
              <span className="empty-icon">!</span>
              <strong>
                {journeyQuery.error.message.includes("No journey")
                  ? "No route found"
                  : "Journey search failed"}
              </strong>
              <span>{journeyQuery.error.message}</span>
              <button
                type="button"
                className="text-action"
                onClick={() => void journeyQuery.refetch()}
              >
                Try again
              </button>
            </div>
          )}
          {response?.journeys.length === 0 && !journeyQuery.isFetching && (
            <div className="empty-card">
              <span className="empty-icon">↗</span>
              <strong>No routes match these options</strong>
              <span>Try removing an avoided line or adjusting the transfer allowance.</span>
              <button className="text-action" type="button" onClick={() => setAvoidLines([])}>
                Clear avoided lines
              </button>
            </div>
          )}
          {!fromId || !toId ? (
            <div className="empty-card welcome-card">
              <div className="welcome-icon">↗</div>
              <strong>Plan your next journey</strong>
              <span>
                Choose two stations to compare the fastest route with lower-change options.
              </span>
              <div className="popular-routes">
                <button
                  type="button"
                  onClick={() => {
                    const a = stations.find(
                      (station) => station.name === "King's Cross St. Pancras",
                    );
                    const b = stations.find((station) => station.name === "Victoria");
                    if (a && b) {
                      setFromId(a.id);
                      setToId(b.id);
                    }
                  }}
                >
                  King’s Cross <i>→</i> Victoria
                </button>
                <button
                  type="button"
                  onClick={() => {
                    const a = stations.find((station) => station.name === "Waterloo");
                    const b = stations.find((station) => station.name === "Canary Wharf");
                    if (a && b) {
                      setFromId(a.id);
                      setToId(b.id);
                    }
                  }}
                >
                  Waterloo <i>→</i> Canary Wharf
                </button>
              </div>
            </div>
          ) : null}
          {response && (
            <div className="journey-list" aria-label="Journey options">
              {response.journeys.map((journey, index) => (
                <JourneyCard
                  key={`${journey.stationIds.join("-")}-${journey.legs.map((leg) => leg.lineId).join("-")}`}
                  journey={journey}
                  index={index}
                  selected={index === selectedIndex}
                  stations={stationById}
                  onClick={() => setSelectedIndex(index)}
                  reduceMotion={reduceMotion}
                />
              ))}
            </div>
          )}

          {disruptedSelectedLines.length > 0 && (
            <div className="disruption-alert" role="status">
              <span>!</span>
              <div>
                <strong>Selected route may be affected</strong>
                <small>
                  {disruptedSelectedLines.map((line) => line.name).join(", ")} has a service
                  disruption.
                </small>
              </div>
              <button
                type="button"
                onClick={() => void journeyQuery.refetch()}
                aria-label="Recalculate journey"
              >
                ↻
              </button>
            </div>
          )}
          <StatusBoard lines={lines} />
          {response && (
            <div className="data-note">
              {response.data.stale ? "Saved data" : "TfL network snapshot"} · Updated{" "}
              {formatSnapshotTime(response.data.snapshotAt)}
            </div>
          )}
          <button
            className="underhood-toggle"
            type="button"
            aria-expanded={underTheHood}
            onClick={() => setUnderTheHood((value) => !value)}
          >
            <span>Under the hood</span>
            <span>{underTheHood ? "−" : "+"}</span>
          </button>
          <AnimatePresence initial={false}>
            {underTheHood && (
              <motion.div
                className="underhood-panel"
                initial={{ opacity: 0, height: 0 }}
                animate={{ opacity: 1, height: "auto" }}
                exit={{ opacity: 0, height: 0 }}
              >
                {response ? (
                  <>
                    <div className="stats-row">
                      <span>Algorithm</span>
                      <strong>{response.stats.algorithm}</strong>
                    </div>
                    <div className="stats-row">
                      <span>States settled</span>
                      <strong>{response.stats.nodesSettled.toLocaleString()}</strong>
                    </div>
                    <div className="stats-row">
                      <span>Dijkstra runs</span>
                      <strong>{response.stats.dijkstraRuns}</strong>
                    </div>
                    <div className="stats-row">
                      <span>Server compute</span>
                      <strong>{response.stats.computeTimeMicros.toLocaleString()} μs</strong>
                    </div>
                    <div className="stats-row">
                      <span>Snapshot</span>
                      <strong>{formatSnapshotTime(response.data.snapshotAt)}</strong>
                    </div>
                  </>
                ) : (
                  <p>Route search statistics appear after you choose two stations.</p>
                )}
                {metaQuery.data && (
                  <div className="network-meta">
                    {metaQuery.data.stations} stations · {metaQuery.data.lines} lines ·{" "}
                    {metaQuery.data.directedEdges} track links
                  </div>
                )}
              </motion.div>
            )}
          </AnimatePresence>
          <footer className="panel-footer">
            <span>Powered by TfL Open Data</span>
            <span>Data © TfL</span>
          </footer>
        </section>
        {stationsQuery.data && stations.length > 0 && (
          <div className="active-map-hint">
            Select a station on the map for{" "}
            <b>{activeTarget === "from" ? "origin" : "destination"}</b>
          </div>
        )}
        <CommandPalette
          key={activeTarget}
          open={paletteOpen}
          onOpenChange={setPaletteOpen}
          initialTarget={activeTarget}
          onChoose={chooseStation}
        />
      </main>
    </LazyMotion>
  );
}

export default App;
