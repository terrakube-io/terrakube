import { describeStatus } from "../projectStatus";

describe("describeStatus", () => {
  it("names a rejected run discarded, in a neutral tone", () => {
    expect(describeStatus("rejected")).toEqual({ label: "Discarded", tone: "neutral" });
  });
});
