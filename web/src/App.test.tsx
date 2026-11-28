import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { cleanup, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import App from "./App";
import { api, type JourneysResponse, type Line, type Meta, type Station } from "./api/client";

vi.mock("./components/MapView", () => ({
  default: () => <div aria-label="Interactive Tube map" />,
}));

const victoria: Station = {
  id: "victoria",
  name: "Victoria",
  latitude: 51.4965,
  longitude: -0.1447,
  lines: [{ id: "victoria", name: "Victoria", colour: "#0098D4" }],
};
const kingsCross: Station = {
  id: "kings-cross",
  name: "King's Cross St. Pancras",
  latitude: 51.5308,
  longitude: -0.1238,
  lines: [{ id: "victoria", name: "Victoria", colour: "#0098D4" }],
};
const lines: Line[] = [
  {
    id: "victoria",
    name: "Victoria",
    colour: "#0098D4",
    status: "Good Service",
    severity: 10,
    reason: "",
  },
];
const meta: Meta = {
  snapshotAt: "2026-11-28T02:00:00Z",
  source: "fixture",
  stale: false,
  stations: 272,
  lines: 11,
  directedEdges: 756,
  fallbackTimeEdges: 28,
  appVersion: "2.0.0",
  gitCommit: "test",
};
const journeyResponse: JourneysResponse = {
  from: kingsCross,
  to: victoria,
  mode: "pareto",
  journeys: [
    {
      label: "Direct",
      stationIds: ["kings-cross", "victoria"],
      totalSeconds: 330,
      totalMinutes: 5.5,
      interchanges: 0,
      legs: [
        {
          lineId: "victoria",
          lineName: "Victoria",
          colour: "#0098D4",
          stationIds: ["kings-cross", "victoria"],
          stations: ["King's Cross St. Pancras", "Victoria"],
          runSeconds: 330,
          transferPenaltySeconds: 0,
        },
      ],
    },
  ],
  stats: {
    algorithm: "pareto-label-setting",
    nodesSettled: 4,
    dijkstraRuns: 0,
    generatedCandidates: 0,
    computeTimeMicros: 41,
    cacheHit: false,
  },
  data: { snapshotAt: meta.snapshotAt, source: "fixture", stale: false, lastRefreshError: null },
};

function renderApp() {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(
    <QueryClientProvider client={client}>
      <App />
    </QueryClientProvider>,
  );
}

describe("journey planner", () => {
  afterEach(cleanup);

  beforeEach(() => {
    localStorage.clear();
    history.replaceState(null, "", "/");
    vi.restoreAllMocks();
    vi.spyOn(api, "stations").mockResolvedValue([kingsCross, victoria]);
    vi.spyOn(api, "lines").mockResolvedValue(lines);
    vi.spyOn(api, "meta").mockResolvedValue(meta);
    vi.spyOn(api, "search").mockImplementation(async (query) => {
      const normalized = query.toLowerCase();
      return [kingsCross, victoria].filter((station) =>
        station.name.toLowerCase().includes(normalized),
      );
    });
    vi.spyOn(api, "journeys").mockResolvedValue(journeyResponse);
  });

  it("searches stations and shows a direct route result", async () => {
    const user = userEvent.setup();
    renderApp();

    await user.type(await screen.findByRole("combobox", { name: "From" }), "King's Cross");
    await user.click(await screen.findByRole("option", { name: /King's Cross St. Pancras/ }));
    await user.type(screen.getByRole("combobox", { name: "To" }), "Victoria");
    await user.click(await screen.findByRole("option", { name: /Victoria/ }));

    expect(
      await screen.findByRole("heading", { name: "King's Cross St. Pancras to Victoria" }),
    ).toBeInTheDocument();
    expect(await screen.findByText("Direct", { selector: ".journey-label" })).toBeInTheDocument();
    expect(screen.getByText("6 min")).toBeInTheDocument();
    await waitFor(() =>
      expect(api.journeys).toHaveBeenCalledWith(
        expect.objectContaining({ from: "kings-cross", to: "victoria" }),
        expect.anything(),
      ),
    );
  });

  it("shows the empty state before a trip is selected", async () => {
    renderApp();
    expect(await screen.findByText("Plan your next journey")).toBeInTheDocument();
  });

  it("keeps the selected trip in the shareable URL", async () => {
    const user = userEvent.setup();
    renderApp();
    await user.type(await screen.findByRole("combobox", { name: "From" }), "King's Cross");
    await user.click(await screen.findByRole("option", { name: /King's Cross St. Pancras/ }));
    await user.type(screen.getByRole("combobox", { name: "To" }), "Victoria");
    await user.click(await screen.findByRole("option", { name: /Victoria/ }));
    await waitFor(() => expect(location.search).toContain("from=kings-cross"));
    expect(location.search).toContain("to=victoria");
  });

  it("opens the keyboard command palette and selects a station", async () => {
    const user = userEvent.setup();
    renderApp();
    await user.keyboard("{Control>}k{/Control}");
    const search = await screen.findByRole("combobox", { name: "Search all stations" });
    await user.type(search, "Victoria");
    await user.click(await screen.findByRole("option", { name: /Victoria/ }));

    expect(screen.getByRole("combobox", { name: "From" })).toHaveValue("Victoria");
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  });
});
