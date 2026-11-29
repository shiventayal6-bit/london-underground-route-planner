import { useEffect, useMemo, useRef, useState } from "react";
import * as maplibregl from "maplibre-gl";
import mapWorkerUrl from "maplibre-gl/dist/maplibre-gl-worker.mjs?url";
import type { GeoJSONSource, Map as MapLibreMap, Marker } from "maplibre-gl";
import type { Journey, Station } from "../api/client";

type Theme = "dark" | "light";
type Target = "from" | "to";
type MapViewProps = {
  stations: Station[];
  journey: Journey | undefined;
  from: Station | undefined;
  to: Station | undefined;
  theme: Theme;
  onChooseStation: (station: Station) => void;
  onMoveStation: (target: Target, station: Station) => void;
};

const emptyCollection = { type: "FeatureCollection" as const, features: [] };
maplibregl.setWorkerUrl(mapWorkerUrl);

export default function MapView({
  stations,
  journey,
  from,
  to,
  theme,
  onChooseStation,
  onMoveStation,
}: MapViewProps) {
  const mapSupported = typeof WebGL2RenderingContext !== "undefined";
  const containerRef = useRef<HTMLDivElement>(null);
  const mapRef = useRef<MapLibreMap | null>(null);
  const stationRef = useRef(stations);
  const markerRefs = useRef<{ from?: Marker; to?: Marker }>({});
  const onChooseRef = useRef(onChooseStation);
  const onMoveRef = useRef(onMoveStation);
  const [styleReady, setStyleReady] = useState(false);
  const [mapError, setMapError] = useState(false);
  const [drawnRouteKey, setDrawnRouteKey] = useState("");
  const lineCount = useMemo(
    () => new Set(stations.flatMap((station) => station.lines.map((line) => line.id))).size,
    [stations],
  );

  useEffect(() => {
    onChooseRef.current = onChooseStation;
    onMoveRef.current = onMoveStation;
    stationRef.current = stations;
  }, [onChooseStation, onMoveStation, stations]);

  useEffect(() => {
    if (!containerRef.current) return;
    setStyleReady(false);
    setMapError(false);
    if (!mapSupported) return;
    let map: MapLibreMap;
    try {
      map = new maplibregl.Map({
        container: containerRef.current,
        style:
          theme === "dark"
            ? "https://basemaps.cartocdn.com/gl/dark-matter-gl-style/style.json"
            : "https://basemaps.cartocdn.com/gl/positron-gl-style/style.json",
        center: [-0.118, 51.508],
        zoom: 10.3,
        attributionControl: false,
        pitchWithRotate: false,
        dragRotate: false,
        maxPitch: 0,
      });
    } catch {
      window.setTimeout(() => {
        setMapError(true);
        setStyleReady(true);
      }, 0);
      return;
    }
    mapRef.current = map;
    let stationPopup: maplibregl.Popup | undefined;
    map.addControl(new maplibregl.AttributionControl({ compact: true }), "bottom-right");

    const addSourcesAndLayers = () => {
      if (map.getSource("tube-stations")) return;
      map.addSource("tube-stations", { type: "geojson", data: emptyCollection });
      map.addSource("journey-legs", { type: "geojson", data: emptyCollection, lineMetrics: true });
      map.addLayer({
        id: "journey-route-casing",
        type: "line",
        source: "journey-legs",
        layout: { "line-cap": "round", "line-join": "round" },
        paint: {
          "line-color": theme === "dark" ? "#101417" : "#ffffff",
          "line-width": 9,
          "line-opacity": 0.92,
        },
      });
      map.addLayer({
        id: "journey-route",
        type: "line",
        source: "journey-legs",
        layout: { "line-cap": "round", "line-join": "round" },
        paint: { "line-color": ["get", "colour"], "line-width": 5, "line-opacity": 0.98 },
      });
      map.addLayer({
        id: "station-points",
        type: "circle",
        source: "tube-stations",
        paint: {
          "circle-radius": ["interpolate", ["linear"], ["zoom"], 8, 2.2, 11, 3.5, 15, 6],
          "circle-color": ["case", ["get", "interchange"], "#f2b98e", ["get", "colour"]],
          "circle-stroke-color": theme === "dark" ? "#172126" : "#ffffff",
          "circle-stroke-width": ["interpolate", ["linear"], ["zoom"], 8, 0.7, 14, 1.8],
        },
      });
      map.on("click", "station-points", (event) => {
        const feature = event.features?.[0];
        const stationId = feature?.properties?.id;
        const station = stationRef.current.find((candidate) => candidate.id === stationId);
        if (station) onChooseRef.current(station);
      });
      map.on("mouseenter", "station-points", () => {
        map.getCanvas().style.cursor = "pointer";
      });
      map.on("mousemove", "station-points", (event) => {
        const stationId = event.features?.[0]?.properties?.id;
        const station = stationRef.current.find((candidate) => candidate.id === stationId);
        if (!station) return;
        const tooltip = document.createElement("div");
        tooltip.className = "station-tooltip";
        const name = document.createElement("strong");
        name.textContent = station.name;
        const lines = document.createElement("div");
        lines.className = "station-tooltip-lines";
        station.lines.forEach((line) => {
          const label = document.createElement("span");
          const marker = document.createElement("i");
          marker.style.backgroundColor = line.colour;
          const lineName = document.createElement("small");
          lineName.textContent = line.name;
          label.append(marker, lineName);
          lines.append(label);
        });
        tooltip.append(name, lines);
        if (!stationPopup) {
          stationPopup = new maplibregl.Popup({
            closeButton: false,
            closeOnClick: false,
            offset: 10,
          });
        }
        stationPopup.setDOMContent(tooltip).setLngLat(event.lngLat).addTo(map);
      });
      map.on("mouseleave", "station-points", () => {
        map.getCanvas().style.cursor = "";
        stationPopup?.remove();
      });
      setStyleReady(true);
    };
    map.on("style.load", addSourcesAndLayers);
    map.on("error", () => setMapError(true));

    return () => {
      markerRefs.current.from?.remove();
      markerRefs.current.to?.remove();
      markerRefs.current = {};
      stationPopup?.remove();
      map.remove();
      mapRef.current = null;
    };
    // A theme change swaps the base style and its line and label colors.
  }, [theme, mapSupported]);

  useEffect(() => {
    if (!styleReady || !mapRef.current) return;
    const map = mapRef.current;
    const source = map.getSource("tube-stations") as GeoJSONSource | undefined;
    source?.setData({
      type: "FeatureCollection",
      features: stations.map((station) => ({
        type: "Feature" as const,
        geometry: { type: "Point" as const, coordinates: [station.longitude, station.latitude] },
        properties: {
          id: station.id,
          name: station.name,
          interchange: station.lines.length > 1,
          colour: station.lines.length === 1 ? (station.lines[0]?.colour ?? "#93a0a7") : "#93a0a7",
        },
      })),
    });
    if (journey) {
      const routeKey = `${theme}|${journey.stationIds.join(",")}|${journey.legs.map((leg) => leg.lineId).join(",")}`;
      const stationsById = new Map(stations.map((station) => [station.id, station]));
      const features = journey.legs.flatMap((leg, index) => {
        const coordinates = leg.stationIds.flatMap((id) => {
          const station = stationsById.get(id);
          return station ? [[station.longitude, station.latitude]] : [];
        });
        return coordinates.length > 1
          ? [
              {
                type: "Feature" as const,
                geometry: { type: "LineString" as const, coordinates },
                properties: { lineId: leg.lineId, colour: leg.colour, order: index },
              },
            ]
          : [];
      });
      const routeSource = map.getSource("journey-legs") as GeoJSONSource | undefined;
      const startTime = performance.now();
      let frame = 0;
      const drawRoute = (now: number) => {
        const progress = window.matchMedia("(prefers-reduced-motion: reduce)").matches
          ? 1
          : Math.min(1, (now - startTime) / 720);
        const drawnFeatures = features.flatMap((feature) => {
          const coordinates = feature.geometry.coordinates;
          if (coordinates.length < 2) return [];
          const position = progress * (coordinates.length - 1);
          const lastVisible = Math.floor(position);
          const visibleCoordinates = coordinates.slice(0, lastVisible + 1);
          if (progress < 1 && lastVisible < coordinates.length - 1) {
            const next = coordinates[lastVisible + 1];
            const previous = coordinates[lastVisible];
            if (next && previous) {
              const fraction = position - lastVisible;
              const previousLongitude = previous[0];
              const previousLatitude = previous[1];
              const nextLongitude = next[0];
              const nextLatitude = next[1];
              if (
                previousLongitude !== undefined &&
                previousLatitude !== undefined &&
                nextLongitude !== undefined &&
                nextLatitude !== undefined
              ) {
                visibleCoordinates.push([
                  previousLongitude + (nextLongitude - previousLongitude) * fraction,
                  previousLatitude + (nextLatitude - previousLatitude) * fraction,
                ]);
              }
            }
          }
          return visibleCoordinates.length > 1
            ? [
                {
                  ...feature,
                  geometry: { ...feature.geometry, coordinates: visibleCoordinates },
                },
              ]
            : [];
        });
        routeSource?.setData({ type: "FeatureCollection", features: drawnFeatures });
        if (progress < 1) frame = requestAnimationFrame(drawRoute);
        else setDrawnRouteKey(routeKey);
      };
      frame = requestAnimationFrame(drawRoute);
      const routeCoordinates = journey.stationIds.flatMap((id) => {
        const station = stationsById.get(id);
        return station ? [[station.longitude, station.latitude] as [number, number]] : [];
      });
      const firstCoordinate = routeCoordinates[0];
      if (firstCoordinate && routeCoordinates.length > 1) {
        const bounds = routeCoordinates
          .slice(1)
          .reduce(
            (value, coordinate) => value.extend(coordinate),
            new maplibregl.LngLatBounds(firstCoordinate, firstCoordinate),
          );
        const mobile = window.innerWidth <= 700;
        map.fitBounds(bounds, {
          padding: {
            top: 56,
            right: mobile ? 24 : 72,
            bottom: mobile ? Math.round(window.innerHeight * 0.72) : 70,
            left: mobile ? 24 : 460,
          },
          maxZoom: 13.5,
          duration: 900,
        });
      }
      return () => cancelAnimationFrame(frame);
    } else {
      (map.getSource("journey-legs") as GeoJSONSource | undefined)?.setData(emptyCollection);
    }
  }, [journey, stations, styleReady, theme]);

  useEffect(() => {
    if (!styleReady || !mapRef.current) return;
    const map = mapRef.current;
    const placeMarker = (target: Target, station?: Station) => {
      const current = markerRefs.current[target];
      if (!station) {
        current?.remove();
        delete markerRefs.current[target];
        return;
      }
      const element = document.createElement("button");
      element.className = `map-pin map-pin-${target}`;
      element.type = "button";
      element.setAttribute(
        "aria-label",
        `${target === "from" ? "Origin" : "Destination"}: ${station.name}. Drag to another station.`,
      );
      element.title = `Drag ${station.name} to another station`;
      if (current) current.remove();
      const marker = new maplibregl.Marker({ element, draggable: true, anchor: "center" })
        .setLngLat([station.longitude, station.latitude])
        .addTo(map);
      marker.on("dragend", () => {
        const location = marker.getLngLat();
        const nearest = stationRef.current.reduce<Station | undefined>((best, candidate) => {
          if (!best) return candidate;
          const bestDistance =
            (best.longitude - location.lng) ** 2 + (best.latitude - location.lat) ** 2;
          const distance =
            (candidate.longitude - location.lng) ** 2 + (candidate.latitude - location.lat) ** 2;
          return distance < bestDistance ? candidate : best;
        }, undefined);
        if (nearest) onMoveRef.current(target, nearest);
      });
      markerRefs.current[target] = marker;
    };
    placeMarker("from", from);
    placeMarker("to", to);
  }, [from, to, styleReady]);

  const focusSelectedJourney = () => {
    const map = mapRef.current;
    if (!map || !journey) return;
    const stationsById = new Map(stations.map((station) => [station.id, station]));
    const coordinates = journey.stationIds.flatMap((id) => {
      const station = stationsById.get(id);
      return station ? [[station.longitude, station.latitude] as [number, number]] : [];
    });
    const firstCoordinate = coordinates[0];
    if (!firstCoordinate || coordinates.length < 2) return;
    const bounds = coordinates
      .slice(1)
      .reduce(
        (value, coordinate) => value.extend(coordinate),
        new maplibregl.LngLatBounds(firstCoordinate, firstCoordinate),
      );
    const mobile = window.innerWidth <= 700;
    map.fitBounds(bounds, {
      padding: {
        top: 72,
        right: mobile ? 24 : 76,
        bottom: mobile ? Math.round(window.innerHeight * 0.72) : 72,
        left: mobile ? 24 : 468,
      },
      maxZoom: 13.5,
      duration: 650,
    });
  };

  const returnToLondon = () => {
    mapRef.current?.easeTo({
      center: [-0.118, 51.508],
      zoom: 10.3,
      bearing: 0,
      pitch: 0,
      duration: 550,
    });
  };

  const resetNorth = () => {
    mapRef.current?.easeTo({ bearing: 0, pitch: 0, duration: 300 });
  };

  return (
    <div
      className="map-frame"
      role="region"
      aria-roledescription="map"
      aria-label="Interactive Tube map"
      data-route-legs={journey?.legs.length ?? 0}
      data-route-ready={Boolean(
        journey &&
        drawnRouteKey ===
          `${theme}|${journey.stationIds.join(",")}|${journey.legs.map((leg) => leg.lineId).join(",")}`,
      )}
    >
      <div ref={containerRef} className="map-canvas" />
      <div className="map-context-chip" aria-label="London Underground map">
        <span className="map-context-icon" aria-hidden="true">
          M
        </span>
        <span className="map-context-copy">
          <strong>London</strong>
          <small>
            {stations.length.toLocaleString()} stations · {lineCount} lines
          </small>
        </span>
      </div>
      <div className="map-controls" role="group" aria-label="Map controls">
        <div className="map-control-group">
          <button
            type="button"
            aria-label="Zoom in"
            title="Zoom in"
            onClick={() => mapRef.current?.zoomIn({ duration: 180 })}
          >
            <span aria-hidden="true">+</span>
          </button>
          <span className="map-control-rule" />
          <button
            type="button"
            aria-label="Zoom out"
            title="Zoom out"
            onClick={() => mapRef.current?.zoomOut({ duration: 180 })}
          >
            <span aria-hidden="true">−</span>
          </button>
        </div>
        <div className="map-control-group map-control-secondary">
          <button
            type="button"
            aria-label={journey ? "Fit selected journey" : "Center on London"}
            title={journey ? "Fit selected journey" : "Center on London"}
            onClick={journey ? focusSelectedJourney : returnToLondon}
          >
            <span aria-hidden="true">⌖</span>
          </button>
          <span className="map-control-rule" />
          <button
            type="button"
            aria-label="Reset map to north"
            title="Reset map to north"
            onClick={resetNorth}
          >
            <span className="north-arrow" aria-hidden="true">
              ↑
            </span>
          </button>
        </div>
      </div>
      <span className="visually-hidden">
        {journey
          ? `Selected route: ${journey.legs.map((leg) => leg.lineName).join(", then ")}. ${journey.stationIds.length} stations.`
          : "Choose stations to see a route drawn on the map."}
      </span>
      <div className="map-fallback-grid" aria-hidden="true" />
      {!styleReady && mapSupported && (
        <div className="map-loading">
          <span className="pulse-dot" /> Preparing London map
        </div>
      )}
      {(mapError || !mapSupported) && (
        <div className="map-error-note">
          Map tiles are unavailable. Journey details are still available in the panel.
        </div>
      )}
      <div className="map-legend" aria-label="Map legend">
        <span>
          <i className="legend-station" /> Station
        </span>
        <span>
          <i className="legend-interchange" /> Interchange
        </span>
      </div>
    </div>
  );
}
