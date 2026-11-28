import { z } from "zod";
import type { components } from "./schema";

const lineReferenceSchema = z.object({ id: z.string(), name: z.string(), colour: z.string() });
const stationSchema = z.object({
  id: z.string(),
  name: z.string(),
  latitude: z.number(),
  longitude: z.number(),
  lines: z.array(lineReferenceSchema),
});
const lineSchema = z.object({
  id: z.string(),
  name: z.string(),
  colour: z.string(),
  status: z.string(),
  severity: z.number().nullable(),
  reason: z.string(),
});
const journeySchema = z.object({
  label: z.string(),
  stationIds: z.array(z.string()),
  totalSeconds: z.number(),
  totalMinutes: z.number(),
  interchanges: z.number(),
  legs: z.array(
    z.object({
      lineId: z.string(),
      lineName: z.string(),
      colour: z.string(),
      stationIds: z.array(z.string()),
      stations: z.array(z.string()),
      runSeconds: z.number(),
      transferPenaltySeconds: z.number(),
    }),
  ),
});
const freshnessSchema = z.object({
  snapshotAt: z.string(),
  source: z.string(),
  stale: z.boolean(),
  lastRefreshError: z.string().nullable(),
});
const journeysSchema = z.object({
  from: stationSchema,
  to: stationSchema,
  mode: z.enum(["pareto", "alternatives"]),
  journeys: z.array(journeySchema),
  stats: z.object({
    algorithm: z.string(),
    nodesSettled: z.number(),
    dijkstraRuns: z.number(),
    generatedCandidates: z.number(),
    computeTimeMicros: z.number(),
    cacheHit: z.boolean(),
  }),
  data: freshnessSchema,
});
const metaSchema = z.object({
  snapshotAt: z.string(),
  source: z.string(),
  stale: z.boolean(),
  stations: z.number(),
  lines: z.number(),
  directedEdges: z.number(),
  fallbackTimeEdges: z.number(),
  appVersion: z.string(),
  gitCommit: z.string(),
});
const statusSchema = z.array(lineSchema);
const searchSchema = z.object({
  stations: z.array(z.object({ station: stationSchema, score: z.number() })),
});

export type Station = components["schemas"]["Station"];
export type Line = components["schemas"]["Line"];
export type Journey = components["schemas"]["Journey"];
export type JourneysResponse = components["schemas"]["JourneysResponse"];
export type Meta = components["schemas"]["Meta"];

async function requestJson<T>(
  path: string,
  schema: z.ZodType<T>,
  signal?: AbortSignal,
): Promise<T> {
  const response = await fetch(
    path,
    signal
      ? { headers: { Accept: "application/json" }, signal }
      : { headers: { Accept: "application/json" } },
  );
  if (!response.ok) {
    const problem = (await response.json().catch(() => null)) as {
      detail?: string;
      title?: string;
    } | null;
    throw new Error(problem?.detail ?? problem?.title ?? `Request failed (${response.status})`);
  }
  return schema.parse(await response.json());
}

export const api = {
  stations: (signal?: AbortSignal) =>
    requestJson<Station[]>("/api/v1/stations", z.array(stationSchema), signal),
  lines: (signal?: AbortSignal) =>
    requestJson<Line[]>("/api/v1/lines", z.array(lineSchema), signal),
  meta: (signal?: AbortSignal) => requestJson<Meta>("/api/v1/meta", metaSchema, signal),
  search: async (query: string, signal?: AbortSignal): Promise<Station[]> => {
    const params = new URLSearchParams({ q: query });
    const result = await requestJson("/api/v1/stations/search?" + params, searchSchema, signal);
    return result.stations.map((item) => item.station);
  },
  journeys: (
    input: {
      from: string;
      to: string;
      mode: "pareto" | "alternatives";
      k: number;
      avoidLines: string[];
      interchangePenalty: number;
    },
    signal?: AbortSignal,
  ) => {
    const params = new URLSearchParams({
      from: input.from,
      to: input.to,
      mode: input.mode,
      k: String(input.k),
      avoidLines: input.avoidLines.join(","),
      interchangePenalty: String(input.interchangePenalty),
    });
    return requestJson<JourneysResponse>(`/api/v1/journeys?${params}`, journeysSchema, signal);
  },
  status: (signal?: AbortSignal) =>
    requestJson<Line[]>("/api/v1/status/stream?once=true", statusSchema, signal),
};

export const lineStatusEventSchema = statusSchema;
