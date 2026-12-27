import { expect, test } from "@playwright/test";
import { execFileSync } from "node:child_process";
import { randomUUID } from "node:crypto";
import { readFileSync, mkdirSync, writeFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const here = dirname(fileURLToPath(import.meta.url));
const read = (path: string) => readFileSync(path, "utf8").trim();
const profile = "tk-4034";
const kube = (...args: string[]) =>
  execFileSync("kubectl", ["--context", profile, "-n", "terrakube", ...args], {
    encoding: "utf8",
  }).trim();
const prefix = randomUUID().slice(0, 8);
const id = (kind: number, n: number) =>
  `${prefix}-4034-4000-8000-${String(kind).padStart(3, "0")}${String(n).padStart(9, "0")}`;
const org = id(1, 1),
  target = id(2, 1),
  control = id(2, 2);
const range = (kind: number, start: number, count: number) =>
  Array.from({ length: count }, (_, i) => id(kind, start + i));
function sql(input: string) {
  return execFileSync(
    "kubectl",
    [
      "--context",
      profile,
      "-n",
      "terrakube",
      "exec",
      "-i",
      "terrakube-postgresql-0",
      "--",
      "sh",
      "-c",
      'export PGPASSWORD="$(cat "$POSTGRES_PASSWORD_FILE")"; exec psql -XqAt -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DATABASE"',
    ],
    {
      input: `\\set prefix ${prefix}\n${input}`,
      encoding: "utf8",
      maxBuffer: 4 * 1024 * 1024,
    },
  ).trim();
}

// Read back actual identities, not just counts. Never export item values or login state.
function snapshot() {
  const tables = [
    "project",
    "workspace",
    "collection",
    "reference",
    "item",
    "policy_set",
    "policy_attachment",
    "policy_exemption",
  ];
  return Object.fromEntries(
    tables.map((table) => [
      table,
      JSON.parse(
        sql(`
    SELECT coalesce(json_agg(${["workspace", "reference", "policy_attachment", "policy_exemption"].includes(table) ? "json_build_array(id,project_id)" : "id"} ORDER BY id),'[]')
    FROM ${table} WHERE id LIKE '${prefix}-4034-%';`),
      ),
    ]),
  );
}

test("4034: recover both reads, then delete only payments", async ({
  page,
}, info) => {
  const state = dirname(process.env.KUBECONFIG!);
  expect(read(join(state, "owner"))).toBe(profile);
  expect(
    kube("get", "namespace", "terrakube", "-o", "jsonpath={.metadata.uid}"),
  ).toBe(read(join(state, "namespace-id")));
  const ip = read(join(state, "ip"));
  expect(ip).toMatch(/^\d+\.\d+\.\d+\.\d+$/);
  const base = `https://terrakube-ui.${ip}.sslip.io`;
  const url = base + "/organizations/" + org + "/projects";
  const out = info.outputPath("evidence");
  mkdirSync(out, { recursive: true });
  const save = (name: string, data: unknown) =>
    writeFileSync(join(out, name + ".json"), JSON.stringify(data, null, 2));
  const shot = async (name: string) => {
    await page.screenshot({
      path: join(out, name + ".png"),
      animations: "disabled",
    });
    console.log("Captured", name);
  };
  const requests: {
    name: string;
    continuation: boolean;
    failed: boolean;
    ids: string[];
    links: string[];
  }[] = [];
  const mutations: string[] = [];
  const errors: string[] = [];
  let phase = "login";
  try {
    sql(read(join(here, "seed-4034.sql")));
    const before = snapshot();
    save("before", before);
    expect(before.collection).toHaveLength(1002);
    expect(before.policy_attachment).toHaveLength(1002);
    await page.goto(base);
    await page.getByRole("button", { name: "Sign in" }).click();
    await page.locator("#login").fill("admin@example.com");
    await page
      .locator("#password")
      .fill(JSON.parse(read(join(state, "credentials.json"))).ldap);
    await page.locator("#submit-login").click();
    await page.waitForURL(
      (u) => u.origin === base || u.pathname.includes("approval"),
    );
    if (new URL(page.url()).origin !== base)
      await page.getByRole("button", { name: "Grant Access" }).click();
    await page.waitForFunction(() =>
      Object.keys(localStorage).some((k) => k.startsWith("oidc.user:")),
    );
    phase = "index";
    await page.goto(url);
    for (const name of ["payments", "inventory"])
      await expect(
        page.getByRole("link", { name, exact: true }).first(),
      ).toBeVisible();
    await shot("01-projects");
    let interrupt = "collection";
    page.on("request", (req) => {
      if (
        ["PATCH", "DELETE"].includes(req.method()) &&
        req.url().includes("/api/v1/")
      )
        mutations.push(req.method() + " " + new URL(req.url()).pathname);
    });
    await page.route("**/graphql/api/v1", async (route) => {
      const req = route.request();
      if (req.method() !== "POST") return route.continue();
      const query: string = req.postDataJSON().query;
      const name = query.match(
        /\b(collection|policySet|item)\(filter: .*?sort: "id"/,
      )?.[1];
      // The picker separately counts item IDs. Only inject faults into effective variables or policy preflight.
      if (
        !name ||
        (name === "collection" &&
          (!query.includes("reference(filter:") ||
            query.includes("item(sort:")))
      )
        return route.continue();
      if (name === "item" && !query.includes("sensitive=="))
        return route.continue();
      const continuation = query.includes("id=gt=");
      const failed = continuation && name === interrupt;
      const record = {
        name,
        continuation,
        failed,
        ids: [] as string[],
        links: [] as string[],
      };
      requests.push(record);
      if (failed) {
        interrupt = "";
        return route.fulfill({
          status: 200,
          json: { errors: [{ message: "Simulated later page failure" }] },
        });
      }
      const response = await route.fetch({ timeout: 90000 });
      const body = await response.json();
      if (body.errors?.length)
        errors.push(...body.errors.map((e: any) => e.message.slice(0, 180)));
      if (JSON.stringify(body).includes("synthetic-private-4034"))
        errors.push("Sensitive value returned");
      const node = body.data?.organization?.edges?.[0]?.node;
      const conn =
        name === "item"
          ? node?.collection?.edges?.[0]?.node?.item
          : node?.[name];
      record.ids = conn?.edges.map((edge: any) => edge.node.id) ?? [];
      record.links =
        conn?.edges.flatMap(({ node }: any) =>
          ["attachments", "exemptions", "reference"].flatMap(
            (key) => node[key]?.edges.map((edge: any) => edge.node.id) ?? [],
          ),
        ) ?? [];
      save("queries", requests);
      await route.fulfill({ response });
    });
    page.on("response", async (res) => {
      if (
        !res.url().endsWith("/graphql/api/v1") ||
        res.request().method() !== "POST"
      )
        return;
      const payload = await res.json().catch(() => null);
      if (!res.ok() || !payload) errors.push("GraphQL HTTP " + res.status());
      for (const e of payload?.errors ?? []) {
        if (e.message !== "Simulated later page failure" && errors.length < 5)
          errors.push(e.message.slice(0, 180));
      }
      if (JSON.stringify(payload).includes("synthetic-private-4034"))
        errors.push("Secret returned");
    });
    phase = "variables";
    await page.goto(url + "/" + target + "/variables");
    const panel = page.locator(".project-effective-variables");
    const retry = panel.getByRole("button", { name: "Retry" });
    await expect(retry).toBeVisible();
    expect(
      requests.some((r) => r.name === "collection" && r.failed),
    ).toBeTruthy();
    await expect(panel.locator("table")).toHaveCount(0);
    const picker = page
      .locator(".project-settings-panel")
      .filter({ has: page.getByLabel("Collection to attach") });
    await expect(
      picker
        .locator("tbody tr[data-row-key]")
        .or(picker.locator(".ant-alert-error"))
        .first(),
    ).toBeVisible();
    await expect(picker.locator("tbody tr[data-row-key]")).toHaveCount(501, {
      timeout: 5000,
    });
    await expect(
      picker
        .locator("tr")
        .filter({ hasText: "config-1002" })
        .locator("td")
        .nth(1),
    ).toHaveText("501");
    await expect(picker.locator(".ant-alert-error")).toHaveCount(0);
    await panel.scrollIntoViewIfNeeded();
    await shot("02-variables-retry");
    const start = requests.length;
    await retry.click();
    const rows = panel.locator("tbody tr[data-row-key]");
    await expect(rows).toHaveCount(503);
    const expected = Array.from({ length: 501 }, (_, i) => [
      i === 500 ? "A_LATE_PAGE" : "SETTING_" + (i + 1),
      "value-" + (i + 1),
      'collection "config-1002" (project)',
    ]);
    expected.push(
      ["A_MASKED", "(sensitive)", 'collection "config-502" (workspace)'],
      ["A_OVERRIDE", "workspace", "workspace"],
    );
    const rendered = await rows.evaluateAll((trs) =>
      trs.map((tr) =>
        Array.from(tr.querySelectorAll("td"), (td) =>
          td.textContent!.trim().replace(/ env$/, ""),
        ),
      ),
    );
    expect(rendered.sort()).toEqual(expected.sort());
    const recovered = requests.slice(start);
    expect(
      recovered.filter((r) => r.name === "collection").flatMap((r) => r.ids),
    ).toEqual(range(4, 502, 501));
    expect(
      recovered.some((r) => r.name === "item" && r.ids.includes(id(6, 501))),
    ).toBeTruthy();
    await panel
      .locator("h3")
      .evaluate((el) => el.scrollIntoView({ block: "start" }));
    await shot("03-variables");
    phase = "preflight";

    await page.goto(url + "/" + target + "/settings");
    interrupt = "policySet";
    await page.locator(".project-delete-button").click();
    const dialog = page.getByRole("dialog");
    const confirm = dialog.getByRole("button", {
      name: "Move to Unassigned, then delete",
    });
    const input = dialog.getByLabel("Project name");
    await expect(dialog.getByRole("button", { name: "Retry" })).toBeVisible();
    expect(
      requests.some((r) => r.name === "policySet" && r.failed),
    ).toBeTruthy();
    await input.fill("payments");
    await expect(confirm).toBeDisabled();
    await shot("04-delete-retry");
    const blocked = snapshot();
    save("blocked", blocked);
    expect(blocked).toEqual(before);
    expect(mutations).toHaveLength(0);
    const restart = requests.length;
    await dialog.getByRole("button", { name: "Retry" }).click();
    await expect(dialog).toContainText("501 attachments, 2 exemptions");
    await expect(dialog).toContainText("501 project-scoped collections");
    const checked = requests.slice(restart);
    for (const [name, kind] of [
      ["policySet", 9],
      ["collection", 4],
    ] as const) {
      expect(
        checked.filter((r) => r.name === name).flatMap((r) => r.ids),
      ).toEqual(range(kind, 502, 501));
    }
    expect(checked.flatMap((r) => r.links).sort()).toEqual(
      [
        ...range(5, 502, 501),
        ...range(10, 502, 501),
        id(11, 502),
        id(11, 1002),
      ].sort(),
    );
    expect(errors).toEqual([]);
    await expect(input).toHaveValue("");
    await input.fill("payments");
    await expect(confirm).toBeEnabled();
    await shot("05-delete-confirm");
    phase = "delete";
    await confirm.click();
    await Promise.race([
      page.waitForURL(url, { timeout: 360000 }),
      dialog
        .locator(".ant-alert-error")
        .waitFor({ state: "visible", timeout: 360000 })
        .then(() => {
          throw new Error("Delete failed");
        }),
    ]);
    phase = "persistence";
    const after = snapshot();
    save("after", after);
    const preserved = structuredClone(before);
    preserved.project = [control];
    preserved.workspace = before.workspace.map(([key, p]: string[]) => [
      key,
      p === target ? null : p,
    ]);
    for (const key of ["reference", "policy_attachment", "policy_exemption"])
      preserved[key] = before[key].filter((row: string[]) => row[1] !== target);
    expect(after).toEqual(preserved);
    await page.reload();
    await expect(
      page.getByText("Unassigned", { exact: true }).first(),
    ).toBeVisible();
    await expect(
      page.getByRole("link", { name: "payments", exact: true }),
    ).toHaveCount(0);
    await page.goto(base + "/organizations/" + org + "/workspaces");
    for (const name of ["payments-api", "payments-db"])
      await expect(page.getByText(name, { exact: true }).first()).toBeVisible();
    await shot("06-unassigned");
    await page.goto(url + "/" + control + "/workspaces");
    for (const name of ["inventory-api", "inventory-db"])
      await expect(page.getByText(name, { exact: true }).first()).toBeVisible();
    await shot("07-control");
    expect(mutations.filter((m) => m.startsWith("DELETE "))).toHaveLength(1005);
    expect(mutations.filter((m) => m.startsWith("PATCH "))).toHaveLength(2);
    expect(errors).toEqual([]);
  } catch (error) {
    if (phase !== "login") await shot("failure-" + phase).catch(() => {});
    console.log(
      "Stopped at",
      phase,
      errors.slice(0, 3),
      requests.map((r) => [r.name, r.ids.length, r.failed]),
      mutations.length,
    );
    throw error;
  } finally {
    save("mutations", mutations);
  }
});
