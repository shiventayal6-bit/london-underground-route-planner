# ADR 009: MapLibre instead of Leaflet

**Context.** The original map used Leaflet; the rebuilt UI needs vector styling, smooth route drawing, and one GeoJSON source for stations.

**Decision.** Use MapLibre GL JS with CARTO's public dark and light styles.

**Alternatives.** Keep Leaflet or use a paid map SDK.

**Consequences.** Vector layers support route animation, zoom-scaled stations, and theme-specific maps without an API key. The basemap depends on a third-party tile service and the lazy-loaded MapLibre chunk is relatively large.
