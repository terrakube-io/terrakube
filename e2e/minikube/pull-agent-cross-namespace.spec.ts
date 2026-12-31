import { test, expect } from "@playwright/test";
import { execFileSync, spawn } from "node:child_process";
import { readFileSync, writeFileSync, mkdirSync } from "node:fs";
import { join, dirname } from "node:path";
import { fileURLToPath } from "node:url";
import { randomUUID } from "node:crypto";

const here = dirname(fileURLToPath(import.meta.url));
const profile = "tk-pull-3526";
const state = join(
  process.env.HOME!,
  ".local/state/terrakube-minikube",
  profile,
);
const read = (name: string) => readFileSync(join(state, name), "utf8").trim();
const env = {
  ...process.env,
  KUBECONFIG: join(state, "kubeconfig"),
  SSL_CERT_FILE: join(state, "rootCA.pem"),
};
const remote = "terrakube-pull";
function kube(...args: string[]) {
  return execFileSync("kubectl", args, {
    env,
    encoding: "utf8",
    timeout: 180000,
  }).trim();
}
const org = "d9b58bd3-f3fc-4056-a026-1163297e80a8";
const id = randomUUID().slice(0, 8);

test("pull-agent-cross-namespace", async ({ page, request }) => {
  expect(read("owner")).toBe(profile);
  expect(kube("config", "current-context")).toBe(profile);
  for (const [name, file] of [
    ["terrakube", "namespace-id"],
    [remote, "pull-uid"],
  ])
    expect(kube("get", "ns", name, "-o", "jsonpath={.metadata.uid}")).toBe(
      read(file),
    );
  const base = "https://terrakube-ui." + read("ip") + ".sslip.io";
  const host = "terrakube-api." + read("ip") + ".sslip.io";
  const api = "https://" + host;
  const dir = join(state, id);
  mkdirSync(dir, { mode: 0o700 });
  await page.goto(base);
  await page.getByRole("button", { name: "Sign in" }).click();
  await page.locator("#login").fill("admin@example.com");
  await page
    .locator("#password")
    .fill(JSON.parse(read("credentials.json")).ldap);
  await page.locator("#submit-login").click();
  await page.waitForURL(
    (u) => u.origin === base || u.pathname.includes("approval"),
  );
  if (new URL(page.url()).origin !== base)
    await page.getByRole("button", { name: "Grant Access" }).click();
  await page.waitForFunction(() =>
    Object.keys(localStorage).some((k) => k.startsWith("oidc.user:")),
  );
  const token = await page.evaluate(
    () =>
      JSON.parse(
        localStorage[
          Object.keys(localStorage).find((k) => k.startsWith("oidc.user:"))!
        ],
      ).access_token,
  );
  const headers = {
    Authorization: "Bearer " + token,
    "Content-Type": "application/vnd.api+json",
  };
  const config = join(dir, "tf.tfrc.json");
  writeFileSync(
    config,
    JSON.stringify({ credentials: { [host]: { token } } }),
    { mode: 0o600 },
  );
  const root = api + "/api/v1/organization/" + org;
  await page.goto(base + "/organizations/" + org + "/settings/agents");
  await page.getByRole("button", { name: "Add an agent pool" }).first().click();
  const modal = page.getByRole("dialog");
  await modal.getByLabel("Name", { exact: true }).fill("Outbound " + id);
  await modal.getByLabel("Description").fill("Minikube cross-namespace test");
  await modal.getByText("Pull", { exact: true }).click();
  await modal.getByRole("spinbutton").fill("3");
  const created = page.waitForResponse(
    (r) => r.url().includes("/agent") && r.request().method() === "POST",
  );
  await modal.getByRole("button", { name: "Add agent pool" }).click();
  const response = await created;
  expect(response.ok()).toBeTruthy();
  const agent = (await response.json()).data.id;
  const admin = api + "/agents/v1/" + agent;
  // Both requests must work on a newly created Agent with no authority row.
  const [enrollment, metricResponse] = await Promise.all([
    request.post(admin + "/enrollment/rotate", { headers }),
    request.post(admin + "/metrics/rotate", { headers }),
  ]);
  expect(metricResponse.ok()).toBeTruthy();
  expect(metricResponse.headers()["cache-control"]).toContain("no-store");
  expect(enrollment.ok()).toBeTruthy();
  expect(enrollment.headers()["cache-control"]).toContain("no-store");
  const secret = join(dir, "token");
  writeFileSync(secret, (await enrollment.json()).token, { mode: 0o600 });
  const runs = async () =>
    (await (await request.get(admin + "/runners", { headers })).json()) as {
      id: string;
      job: number;
      phase: string;
    }[];
  const active = async () =>
    (await runs()).filter((r) => r.phase === "ACCEPTED");
  const anonymous = await request.post(api + "/executor/v1/work/request", {
    headers: { "X-Runner": randomUUID(), "X-Proof": "invalid" },
  });
  expect(anonymous.status()).toBe(403);
  const csrf = await request.get(api + "/executor/v1/csrf");
  expect(csrf.status()).toBe(200);
  const unknownRunner = await request.post(api + "/executor/v1/work/request", {
    headers: {
      "X-Runner": randomUUID(),
      "X-Proof": "invalid",
      "X-XSRF-TOKEN": (await csrf.json()).token,
    },
  });
  expect(unknownRunner.status()).toBe(401);
  async function workspace(mode: string) {
    const name = mode + "-" + id;
    const ws = await request.post(root + "/workspace", {
      headers,
      data: {
        data: {
          type: "workspace",
          attributes: {
            name,
            branch: "remote-content",
            source: "empty",
            folder: "/",
            iacType: "terraform",
            terraformVersion: "1.16.1",
            executionMode: "remote",
            inheritExecutionMode: false,
            inheritAgent: false,
          },
          relationships: {
            agent: {
              data: mode === "push" ? null : { type: "agent", id: agent },
            },
          },
        },
      },
    });
    expect(ws.ok()).toBeTruthy();
    const wid = (await ws.json()).data.id;
    const grant = await request.post(root + "/workspace/" + wid + "/access", {
      headers,
      data: {
        data: {
          type: "access",
          attributes: {
            name: "TERRAKUBE_ADMIN",
            role: "admin",
            manageState: true,
            manageJob: true,
            manageWorkspace: true,
            planJob: true,
            approveJob: true,
          },
        },
      },
    });
    expect(grant.ok()).toBeTruthy();
    const cwd = join(dir, name);
    mkdirSync(cwd);
    writeFileSync(
      join(cwd, "main.tf"),
      `terraform {
  cloud {
    hostname = "${host}"
    organization = "simple"
    workspaces { name = "${name}" }
  }
}
variable "label" { type = string }
resource "terraform_data" "example" {
  input = var.label
  triggers_replace = var.label
  ${mode.startsWith("slot") ? 'provisioner "local-exec" { command = "sleep 45" }' : ""}
}
output "label" { value = terraform_data.example.output }
`,
    );
    function cli(command: string, answer = "yes", marker = id) {
      const args = [command, "-no-color"];
      if (command !== "init") args.push("-var", "label=" + marker);
      const child = spawn("terraform", args, {
        cwd,
        env: { ...env, TF_CLI_CONFIG_FILE: config },
        timeout: 300000,
      });
      let output = "";
      for (const stream of [child.stdout, child.stderr])
        stream.on("data", (chunk) => (output += chunk));
      child.stdin.end(answer + "\n");
      return new Promise<string>((resolve, reject) => {
        child.on("error", reject);
        child.on("close", (code) => {
          if (
            answer === "no"
              ? code === 1 && output.includes("Apply discarded")
              : code === 0
          )
            resolve(output.replace(/\x1b\[[0-9;]*m/g, ""));
          else
            reject(
              new Error(name + " " + command + " unexpected exit " + code),
            );
        });
      });
    }
    await cli("init");
    return cli;
  }
  const pull = await workspace("pull"),
    push = await workspace("push");
  const metrics = { "X-Metrics": (await metricResponse.json()).token };
  const demand = async () =>
    (
      await request.get(api + "/executor/v1/demand", { headers: metrics })
    ).json();
  const pending = pull("plan");
  await expect.poll(async () => (await demand()).pending).toBe(1);
  expect(await push("plan")).toContain("1 to add");
  expect(await runs()).toHaveLength(0);
  const deployment = "deployment/terrakube-executor";
  const k = (...args: string[]) => kube("-n", remote, ...args);
  // The local chart overlay references a Secret called enrollment.
  k("apply", "-f", join(here, "pull-policy.yaml"));
  const manifest = k(
    "create",
    "secret",
    "generic",
    "enrollment",
    "--from-file=token=" + secret,
    "--dry-run=client",
    "-o",
    "json",
  );
  execFileSync("kubectl", ["-n", remote, "apply", "-f", "-"], {
    input: manifest,
    env,
    stdio: ["pipe", "ignore", "ignore"],
  });
  k("rollout", "restart", deployment);
  k("rollout", "status", deployment, "--timeout=150s");
  expect(await pending).toContain("1 to add");
  await expect.poll(async () => (await runs()).length).toBe(3);
  expect(k("get", "service,ingress", "-o", "name")).toBe("");
  const pods = () =>
    JSON.parse(k("get", "pods", "-o", "json")).items.filter(
      (p: any) => !p.metadata.deletionTimestamp,
    );
  const before = pods();
  expect(before).toHaveLength(3);
  for (const pod of before) {
    const log = k("logs", pod.metadata.name, "-c", "pull-supervisor");
    expect((await runs()).some((r) => log.includes(r.id))).toBeTruthy();
  }
  await page.reload();
  const manageRunners = page
    .locator(".resource-card")
    .filter({ has: page.getByText("Outbound " + id, { exact: true }) })
    .getByRole("button", { name: "Manage runners" });
  await manageRunners.click();
  await expect(modal.getByRole("row")).toHaveCount(4);
  await modal.screenshot({ animations: "disabled", path: join(dir, "runners.png") });
  await modal.getByRole("button", { name: "Close" }).click();
  const slots = await Promise.all(["slot1", "slot2", "slot3"].map(workspace));
  let generation = 0;
  async function batch() {
    generation++;
    const marker = id + "-" + generation;
    const plans = Promise.all(slots.map((cli) => cli("apply", "yes", marker)));
    await expect
      .poll(async () => new Set((await active()).map((r) => r.job)).size, {
        timeout: 210000,
        intervals: [500],
      })
      .toBe(3);
    await manageRunners.click();
    await expect(modal.getByText("ACCEPTED", { exact: true })).toHaveCount(3);
    await modal.screenshot({
      animations: "disabled",
      path: join(dir, "concurrency-" + generation + ".png"),
    });
    await modal.getByRole("button", { name: "Close" }).click();
    for (const result of await plans) expect(result).toContain("1 added");
    await expect.poll(async () => (await active()).length).toBe(0);
  }
  await batch();
  k("delete", "pod", before[0].metadata.name);
  k("rollout", "status", deployment, "--timeout=150s");
  await expect.poll(async () => (await runs()).length).toBe(4);
  expect(pods().map((p: any) => p.metadata.uid)).not.toContain(
    before[0].metadata.uid,
  );
  await batch();
  await Promise.all(
    slots.map(async (cli) =>
      expect(await cli("destroy", "yes", id + "-2")).toContain("1 destroyed"),
    ),
  );
  for (const cli of [pull, push]) {
    expect(await cli("apply")).toContain("1 added");
    expect(await cli("plan")).toContain("No changes");
    await cli("apply", "no", "changed");
    expect(await cli("destroy")).toContain("1 destroyed");
  }
});
