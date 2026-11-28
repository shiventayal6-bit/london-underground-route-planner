import { describe, expect, it } from "vitest";
import { formatDuration, formatSnapshotTime } from "./format";

describe("journey display formatting", () => {
  it("rounds short trips to whole minutes", () => {
    expect(formatDuration(91)).toBe("2 min");
  });

  it("keeps hours readable", () => {
    expect(formatDuration(3_840)).toBe("1 hr 4 min");
  });

  it("handles invalid snapshot dates", () => {
    expect(formatSnapshotTime("bad date")).toBe("Unknown");
  });
});
