import { render, screen, within } from "@testing-library/react";
import { MemoryRouter, Route, Routes } from "react-router-dom";
import { RegistryCards, RegistryTable } from "../../Modules/components/RegistryResults";
import type { ProviderEntry } from "../../Modules/registryCatalogue";

const providers: ProviderEntry[] = [
  {
    id: "p1",
    name: "internal",
    description: "Our own provider",
    kind: "provider",
    origin: "Custom",
    version: "1.0.0",
    source: "acme/internal",
    platforms: 1,
    deprecated: false,
  },
  {
    id: "p2",
    name: "random",
    description: "",
    kind: "provider",
    origin: "Imported",
    namespace: "hashicorp",
    source: "acme/random",
    platforms: 0,
    deprecated: false,
  },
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
    renderAt(<RegistryCards items={providers} />);
    const [internal, random] = screen.getAllByRole("listitem");
    expect(within(internal).getByText("Custom")).toBeInTheDocument();
    expect(within(random).queryByText("Custom")).not.toBeInTheDocument();
  });

  it("is shown on hosted providers in the compact table only", () => {
    renderAt(<RegistryTable items={providers} sort="name" onSort={jest.fn()} />);
    const internalRow = screen.getByRole("link", { name: "internal" }).closest("tr")!;
    const randomRow = screen.getByRole("link", { name: "random" }).closest("tr")!;
    expect(within(internalRow).getByText("Custom")).toBeInTheDocument();
    expect(within(randomRow).queryByText("Custom")).not.toBeInTheDocument();
  });
});
