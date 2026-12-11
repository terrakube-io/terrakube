import { render, screen, within } from "@testing-library/react";
import { MemoryRouter, Route, Routes } from "react-router-dom";
import { ProviderList } from "../ProviderList";
import ProviderTable from "../components/ProviderTable";
import { FlatProvider } from "../types";

const providers: FlatProvider[] = [
  { id: "p1", name: "internal", namespace: "", description: "Our own provider", hosted: true, latestVersion: "1.0.0" },
  { id: "p2", name: "random", namespace: "", description: "", imported: true, registryNamespace: "hashicorp" },
];

const renderAt = (element: React.ReactNode) =>
  render(
    <MemoryRouter initialEntries={["/organizations/org-1/registry?tab=providers"]}>
      <Routes>
        <Route path="/organizations/:orgid/registry" element={element} />
      </Routes>
    </MemoryRouter>
  );

describe("Custom label on hosted providers", () => {
  it("is shown on hosted providers in the card list only", () => {
    renderAt(<ProviderList providers={providers} />);
    const [internal, random] = screen.getAllByRole("listitem");
    expect(within(internal).getByText("Custom")).toBeInTheDocument();
    expect(within(random).queryByText("Custom")).not.toBeInTheDocument();
  });

  it("is shown on hosted providers in the compact table only", () => {
    renderAt(<ProviderTable providers={providers} />);
    const internalRow = screen.getByRole("link", { name: "internal" }).closest("tr")!;
    const randomRow = screen.getByRole("link", { name: "random" }).closest("tr")!;
    expect(within(internalRow).getByText("Custom")).toBeInTheDocument();
    expect(within(randomRow).queryByText("Custom")).not.toBeInTheDocument();
  });
});
