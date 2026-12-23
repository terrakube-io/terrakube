import { expect, test, type Page, type Request } from "@playwright/test";
import { execFileSync } from "node:child_process";
import { readFileSync, mkdirSync, writeFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const profile = "tk-4041";
const read = (path: string) => readFileSync(path, "utf8").trim();
const id = (kind: number, n: number) =>
  "00004041-4041-4000-8000-00" + kind + String(n).padStart(9, "0");
const org = id(1, 1);
const range = (start: number, count: number) =>
  Array.from({ length: count }, (_, i) => start + i);
const label = (kind: number, n: number) =>
  (kind === 2 ? "project-" : "workspace-") + String(n).padStart(4, "0");

function seed(state: string) {
  const kube = (args: string[], input?: string) =>
    execFileSync(
      "kubectl",
      ["--context", profile, "-n", "terrakube", ...args],
      { encoding: "utf8", input },
    ).trim();
  expect(read(join(state, "owner"))).toBe(profile);
  expect(
    kube(["get", "namespace", "terrakube", "-o", "jsonpath={.metadata.uid}"]),
  ).toBe(read(join(state, "namespace-id")));
  const sql = read(fileURLToPath(new URL("./seed-4041.sql", import.meta.url)));
  expect(
    kube(
      [
        "exec",
        "-i",
        "terrakube-postgresql-0",
        "--",
        "sh",
        "-c",
        'export PGPASSWORD="$(cat "$POSTGRES_PASSWORD_FILE")"; exec psql -XqAt -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DATABASE"',
      ],
      sql + "\n",
    ),
  ).toBe("1001|5000|501|501");
}

async function login(
  page: Page,
  base: string,
  email: string,
  password: string,
) {
  await page.goto(base);
  await page.getByRole("button", { name: "Sign in" }).click();
  await page.locator("#login").fill(email);
  await page.locator("#password").fill(password);
  await page.locator("#submit-login").click();
  await page.waitForURL(
    (u) => u.origin === base || u.pathname.includes("approval"),
  );
  if (new URL(page.url()).origin !== base)
    await page.getByRole("button", { name: "Grant Access" }).click();
  await page.waitForFunction(() =>
    Object.keys(localStorage).some((k) => k.startsWith("oidc.user:")),
  );
  // Finish the sign-in redirect before navigating to the first measured page.
  await page.waitForLoadState("networkidle");
}

type Listing = {
  name: string;
  url: string;
  kind: number;
  rows: number[];
  size: number;
  deep: number;
};
function listings(base: string, limited: boolean): Listing[] {
  const projects = base + "/organizations/" + org + "/projects";
  return [
    {
      name: "projects",
      url: projects + "?view=table&sort=%2Bname",
      kind: 2,
      rows: limited
        ? [...range(0, 51).map((n) => 2 * n + 1), 1001]
        : range(1, 1001),
      size: 50,
      deep: limited ? 2 : 11,
    },
    {
      name: "workspaces",
      url: projects + "/" + id(2, 1) + "/workspaces?sort=name_asc",
      kind: 3,
      rows: range(1, 501),
      size: 20,
      deep: 26,
    },
    {
      name: "inbox",
      url: base + "/inbox?org=" + org + "&kind=drifted",
      kind: 3,
      rows: limited ? range(0, 50).map((n) => 503 + 2 * n) : range(502, 501),
      size: 25,
      deep: limited ? 2 : 21,
    },
  ];
}

function isPage(req: Request, listing: Listing) {
  if (!req.url().endsWith("/graphql/api/v1") || req.method() !== "POST")
    return false;
  const { variables, query } = req.postDataJSON();
  return (
    Number(variables?.first) === listing.size &&
    query.includes(listing.kind === 2 ? "projectSummary(" : "workspace(")
  );
}

// Replay the UI's authenticated read, varying only the offset. Keep credentials in memory.
async function verifyPages(page: Page, listing: Listing, req: Request) {
  const { query, variables } = req.postDataJSON();
  const authorization = await req.headerValue("authorization");
  const field = listing.kind === 2 ? "projectSummary" : "workspace";
  for (let after = 0; after < listing.rows.length; after += listing.size) {
    const response = await page.request.post(req.url(), {
      headers: { authorization: authorization! },
      data: { query, variables: { ...variables, after: String(after) } },
    });
    expect(response.ok()).toBeTruthy();
    const body = await response.json();
    await response.dispose();
    expect(body.errors).toBeUndefined();
    const connection = body.data.organization.edges[0].node[field];
    expect(connection.pageInfo.totalRecords).toBe(listing.rows.length);
    expect(
      connection.edges.map((e: { node: { id: string } }) => e.node.id),
    ).toEqual(
      listing.rows
        .slice(after, after + listing.size)
        .map((n) => id(listing.kind, n)),
    );
  }
}

test("4041: project pages at scale", async ({ browser }, info) => {
  const state = dirname(process.env.KUBECONFIG!);
  const ip = read(join(state, "ip"));
  expect(ip).toMatch(/^\d+\.\d+\.\d+\.\d+$/);
  const base = "https://terrakube-ui." + ip + ".sslip.io";
  const projects = base + "/organizations/" + org + "/projects";
  const out = info.outputPath("evidence");
  mkdirSync(out, { recursive: true });
  console.log("Evidence", out);
  seed(state);
  for (const limited of [false, true]) {
    const role = limited ? "member" : "admin";
    const page = await browser.newPage({
      ignoreHTTPSErrors: true,
      viewport: { width: 1520, height: 980 },
    });
    await login(
      page,
      base,
      limited ? "aws@example.com" : "admin@example.com",
      limited ? "aws" : JSON.parse(read(join(state, "credentials.json"))).ldap,
    );
    const samples: {
      action: string;
      ms: number;
      requests: number;
      graphql: number;
    }[] = [];
    const shot = async (name: string) =>
      page.screenshot({
        path: join(out, role + "-" + name + ".png"),
        animations: "disabled",
      });
    const visible = async (text: string) =>
      page
        .getByText(text, { exact: true })
        .first()
        .waitFor({ state: "visible", timeout: 15000 });
    let requests = 0,
      graphql = 0;
    page.on("request", (req) => {
      if (["xhr", "fetch"].includes(req.resourceType())) {
        requests++;
        if (req.url().endsWith("/graphql/api/v1")) graphql++;
      }
    });
    async function measure(
      action: string,
      iteration: number,
      run: () => Promise<void>,
    ) {
      requests = graphql = 0;
      const start = performance.now();
      await run();
      const ms = Math.round(performance.now() - start);
      if (iteration) {
        samples.push({ action, ms, requests, graphql });
        writeFileSync(
          join(out, role + ".json"),
          JSON.stringify(samples, null, 2),
        );
      } else {
        console.log(role, action, ms);
        await shot(action);
      }
    }
    try {
      for (let i = 0; i <= 5; i++) {
        await measure("overview", i, async () => {
          await page.goto(projects + "/" + id(2, 1) + "/overview", {
            waitUntil: "domcontentloaded",
          });
          await visible("501 workspaces");
        });
        for (const listing of listings(base, limited)) {
          const { name, url, kind, rows, size, deep } = listing;
          const at = (index: number) => label(kind, rows[index]);
          const request = page.waitForRequest((req) => isPage(req, listing));
          await measure(name, i, async () => {
            await page.goto(url, { waitUntil: "domcontentloaded" });
            await visible(at(size - 1));
          });
          const first = await request;
          if (!i) await verifyPages(page, listing, first);
          if (deep > 2) {
            await page.goto(url + "&page=" + (deep - 1));
            await visible(at((deep - 2) * size));
          }
          await measure(name + "-page", i, async () => {
            await page.locator(".ant-pagination-next:visible").last().click();
            await visible(at((deep - 1) * size));
          });
          const search = page.getByLabel(
            kind === 2
              ? "Search projects by name or description"
              : "Search workspaces by name",
            { exact: true },
          );
          const match = at(rows.length - 1);
          await measure(name + "-search", i, async () => {
            const result = page.waitForResponse(
              (r) =>
                isPage(r.request(), listing) &&
                r.request().postData()!.includes(match),
            );
            await search.fill(match);
            const body = await (await result).json();
            expect(body.errors).toBeUndefined();
            const connection =
              body.data.organization.edges[0].node[
                kind === 2 ? "projectSummary" : "workspace"
              ];
            expect(connection.pageInfo.totalRecords).toBe(1);
            expect(connection.edges[0].node.id).toBe(
              id(kind, rows[rows.length - 1]),
            );
            await visible(match);
            await expect(
              page
                .locator(".ant-pagination-item-active:visible")
                .getByText(String(deep), { exact: true }),
            ).toHaveCount(0);
          });
          if (!i) {
            await search.clear();
            await visible(at(0));
            if (limited && name !== "workspaces") {
              const denied = label(kind, kind === 2 ? 2 : 502);
              const result = page.waitForResponse(
                (r) =>
                  r.url().endsWith("/graphql/api/v1") &&
                  r.request().postData()?.includes(denied) === true &&
                  (name === "inbox"
                    ? Boolean(
                        r.request().postDataJSON().variables?.driftedFilter,
                      )
                    : isPage(r.request(), listing)),
              );
              await search.fill(denied);
              const body = await (await result).json();
              expect(
                body.data.organization.edges[0].node[
                  kind === 2 ? "projectSummary" : "drifted"
                ].pageInfo.totalRecords,
              ).toBe(0);
              await expect(page.getByText(at(0), { exact: true })).toHaveCount(
                0,
              );
              await shot(name + "-denied");
            }
          }
        }
      }
      if (limited) {
        const projectResponse = page.waitForResponse(
          (r) =>
            r.url().endsWith("/graphql/api/v1") &&
            r.request().postData()?.includes(id(2, 2)) === true &&
            r.request().postDataJSON().query.includes("project(ids:"),
        );
        await page.goto(projects + "/" + id(2, 2));
        const body = await (await projectResponse).json();
        expect(body.errors?.[0]?.message).toContain("Unknown identifier");
        await page
          .getByText(/Unknown identifier/)
          .first()
          .waitFor();
        expect(
          body.data?.organization?.edges[0]?.node.project?.edges ?? [],
        ).toHaveLength(0);
        await expect(
          page.getByText("project-0002", { exact: true }),
        ).toHaveCount(0);
        await shot("project-link-denied");
        const workspaceResponse = page.waitForResponse(
          (r) =>
            r.request().method() === "GET" &&
            r
              .url()
              .includes(
                "/api/v1/organization/" + org + "/workspace/" + id(3, 502),
              ),
        );
        await page.goto(
          base + "/organizations/" + org + "/workspaces/" + id(3, 502),
        );
        expect([403, 404]).toContain((await workspaceResponse).status());
        await page
          .getByText(/^(Access Denied|Workspace not found)$/)
          .first()
          .waitFor();
        await shot("workspace-link-denied");
      }
      for (const action of new Set(samples.map((s) => s.action))) {
        const times = samples
          .filter((s) => s.action === action)
          .map((s) => s.ms)
          .sort((a, b) => a - b);
        expect(times).toHaveLength(5);
        const limit = /-(page|search)$/.test(action) ? 1000 : 2000;
        console.log(role, action, "median ms", times[2]);
        expect.soft(times[2], role + " " + action).toBeLessThanOrEqual(limit);
      }
    } catch (error) {
      await shot("failure");
      throw error;
    } finally {
      await page.close();
    }
  }
});
