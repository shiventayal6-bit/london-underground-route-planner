import { expect, test } from "@playwright/test";
import { readFile } from "node:fs/promises";
import { z } from "zod";
import { lineStatusEventSchema } from "../src/api/client";

const localMapStyle = {
  version: 8,
  sources: {},
  layers: [{ id: "background", type: "background", paint: { "background-color": "#20292d" } }],
};
const rawLineStatusSchema = z.array(
  z.object({
    id: z.string(),
    name: z.string(),
    lineStatuses: z.array(
      z.object({
        statusSeverity: z.number(),
        statusSeverityDescription: z.string(),
        reason: z.string().optional(),
      }),
    ),
  }),
);

test.beforeEach(async ({ page }) => {
  await page.route("https://basemaps.cartocdn.com/gl/**/style.json", (route) => {
    const light = route.request().url().includes("positron");
    return route.fulfill({
      json: {
        ...localMapStyle,
        layers: [
          {
            id: "background",
            type: "background",
            paint: { "background-color": light ? "#e5ecea" : "#20292d" },
          },
        ],
      },
    });
  });
  await page.route("https://fonts.googleapis.com/**", (route) => route.abort());
  await page.route("https://fonts.gstatic.com/**", (route) => route.abort());
  await page.addInitScript(() => localStorage.setItem("tube-theme", "dark"));
});

test("loads the empty state and plans a direct Victoria line journey", async ({ page }) => {
  await page.goto("/");
  await expect(page.getByText("Plan your next journey")).toBeVisible();
  await expect(page.locator(".status-line")).toHaveCount(11);
  await expect(page.locator(".map-loading")).toHaveCount(0);
  await page.screenshot({ path: "../docs/screenshots/empty-state.png", fullPage: false });

  await page.getByRole("combobox", { name: "From" }).fill("King's Cross");
  await page.getByRole("option", { name: /King's Cross St\. Pancras/ }).click();
  await page.getByRole("combobox", { name: "To" }).fill("Victoria");
  await page.getByRole("option", { name: /^Victoria/ }).click();

  await expect(
    page.getByRole("heading", { name: "King's Cross St. Pancras to Victoria" }),
  ).toBeVisible();
  const card = page.locator(".journey-card").first();
  await expect(card.locator(".journey-label")).toHaveText("Direct");
  await expect(card.locator(".leg-line")).toHaveText("Victoria");
  const map = page.getByRole("region", { name: "Interactive Tube map" });
  await expect(map).toHaveAttribute("data-route-legs", "1");
  await expect(map).toHaveAttribute("data-route-ready", "true");
  await expect(map.getByText(/Selected route: Victoria/)).toBeAttached();
  await page.screenshot({ path: "../docs/screenshots/journey-desktop-dark.png", fullPage: false });
  await page.getByRole("button", { name: "Under the hood" }).click();
  await expect(page.getByText("pareto-label-setting")).toBeAttached();
  await page.locator(".planner-panel").evaluate((element) => {
    element.scrollTop = element.scrollHeight;
  });
  await expect(page.getByText("Algorithm", { exact: true })).toBeVisible();
  await page.screenshot({ path: "../docs/screenshots/under-the-hood.png", fullPage: false });
  await page.getByRole("button", { name: /Theme setting dark/ }).click();
  await expect(page.locator("html")).toHaveAttribute("data-theme", "light");
  await page.locator(".planner-panel").evaluate((element) => {
    element.scrollTop = 0;
  });
  await expect(map).toHaveAttribute("data-route-ready", "true");
  await page.screenshot({ path: "../docs/screenshots/journey-desktop-light.png", fullPage: false });
});

test("keeps the planner usable on a mobile viewport", async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  await page.goto("/");
  await expect(page.locator(".status-line")).toHaveCount(11);
  await expect(page.locator(".map-loading")).toHaveCount(0);
  const panel = page.getByRole("region", { name: "Journey planner" });
  await expect(panel).toBeVisible();
  const handle = page.getByRole("button", { name: "Expand planner" });
  await expect(handle).toBeVisible();
  await handle.click();
  await expect(panel).toHaveClass(/sheet-expanded/);
  await page.getByRole("combobox", { name: "From" }).fill("King's Cross");
  await page.getByRole("option", { name: /King's Cross St\. Pancras/ }).click();
  await page.getByRole("combobox", { name: "To" }).fill("Victoria");
  await page.getByRole("option", { name: /^Victoria/ }).click();
  await expect(page.locator(".journey-card")).toBeVisible();
  await page.screenshot({ path: "../docs/screenshots/mobile-bottom-sheet.png", fullPage: false });
});

test("shows a clear retry state when the API is unavailable", async ({ page }) => {
  await page.route("**/api/v1/stations", (route) => route.abort());
  await page.goto("/");
  await expect(
    page.getByRole("alert").getByText("We couldn’t connect to the planner."),
  ).toBeVisible();
  await expect(page.getByRole("button", { name: "Retry" })).toBeVisible();
});

test("shows a captured TfL disruption and recalculates the selected journey", async ({ page }) => {
  const rawFixture: unknown = JSON.parse(
    await readFile(
      new URL("../../tfl/src/test/resources/fixtures/live/status.json", import.meta.url),
      "utf-8",
    ),
  );
  const capturedStatuses = rawLineStatusSchema.parse(rawFixture);
  let fixturePayload = "";
  await page.route("**/api/v1/lines", async (route) => {
    const response = await route.fetch();
    const current: unknown = await response.json();
    const currentLines = lineStatusEventSchema.parse(current);
    const lineStatuses = capturedStatuses.map((line) => {
      const worst = line.lineStatuses.reduce<(typeof line.lineStatuses)[number] | undefined>(
        (selected, status) =>
          !selected || status.statusSeverity < selected.statusSeverity ? status : selected,
        undefined,
      );
      const currentLine = currentLines.find((candidate) => candidate.id === line.id);
      return {
        id: line.id,
        name: line.name,
        colour: currentLine?.colour ?? "#8b969b",
        status: worst?.statusSeverityDescription ?? "Status unavailable",
        severity: worst?.statusSeverity ?? null,
        reason: worst?.reason ?? "",
      };
    });
    fixturePayload = JSON.stringify(lineStatusEventSchema.parse(lineStatuses));
    await route.fulfill({ response, json: lineStatuses });
  });
  let releaseEvent: () => void = () => undefined;
  const eventReady = new Promise<void>((resolve) => {
    releaseEvent = resolve;
  });
  let eventSent = false;
  let journeyRequestCount = 0;
  page.on("request", (request) => {
    if (request.url().includes("/api/v1/journeys?")) journeyRequestCount += 1;
  });
  await page.route("**/api/v1/status/stream", async (route) => {
    if (eventSent) return route.abort();
    eventSent = true;
    await eventReady;
    await route.fulfill({
      status: 200,
      headers: { "content-type": "text/event-stream", "cache-control": "no-cache" },
      body: `event: line-status\nid: 9\ndata: ${fixturePayload}\n\n`,
    });
  });

  await page.goto("/");
  await page.getByRole("combobox", { name: "From" }).fill("Waterloo");
  await page.getByRole("option", { name: /^Waterloo/ }).click();
  await page.getByRole("combobox", { name: "To" }).fill("Canary Wharf");
  await page.getByRole("option", { name: /^Canary Wharf/ }).click();
  await expect(page.locator(".journey-card .leg-line").first()).toHaveText("Jubilee");
  await expect(page.getByText(/Jubilee has a service disruption/)).toBeVisible();
  await page.screenshot({ path: "../docs/screenshots/disruption-alert.png", fullPage: false });

  const beforeStatusUpdate = journeyRequestCount;
  releaseEvent();
  await expect.poll(() => journeyRequestCount).toBeGreaterThan(beforeStatusUpdate);
  await expect(page.getByText(/Jubilee has a service disruption/)).toBeVisible();
});
