import {
  buildResourceOptions,
  getResourceAddress,
  parseState,
  parseOldState,
  setupWorkspaceIncludes,
  workspacePageRequest,
  addsCollection,
} from "../workspaceDataUtils";
import { Resource, VcsType } from "../../types";

const baseResource: Resource = {
  name: "example",
  provider: "registry.terraform.io/hashicorp/random",
  type: "random_pet",
  values: {},
  depends_on: "",
  showDrawer: () => {},
};

describe("getResourceAddress", () => {
  it("returns type.name for a root module resource", () => {
    const resource = { ...baseResource, module: "root_module" };
    expect(getResourceAddress(resource)).toBe("random_pet.example");
  });

  it("returns module.address.type.name for a child module resource", () => {
    const resource = { ...baseResource, module: "module.instances" };
    expect(getResourceAddress(resource)).toBe("module.instances.random_pet.example");
  });

  it('returns type.name["string_key"] when index is a string', () => {
    const resource = { ...baseResource, module: "root_module", name: "users", index: "name.surname" };
    expect(getResourceAddress(resource)).toBe('random_pet.users["name.surname"]');
  });

  it("returns type.name[0] when index is a number", () => {
    const resource = { ...baseResource, module: "root_module", name: "servers", index: 0 };
    expect(getResourceAddress(resource)).toBe("random_pet.servers[0]");
  });

  it('returns module.type.name["string_key"] for child module resource with index', () => {
    const resource = { ...baseResource, module: "module.cluster", name: "node", index: "primary" };
    expect(getResourceAddress(resource)).toBe('module.cluster.random_pet.node["primary"]');
  });
});

describe("buildResourceOptions", () => {
  it("sorts options alphabetically by address, regardless of input order", () => {
    const resources = [
      { ...baseResource, name: "zebra", module: "root_module" },
      { ...baseResource, name: "alpha", module: "root_module" },
      { ...baseResource, name: "middle", module: "root_module" },
    ];

    expect(buildResourceOptions(resources).map((option) => option.value)).toEqual([
      "random_pet.alpha",
      "random_pet.middle",
      "random_pet.zebra",
    ]);
  });

  it("returns matching value and label for each resource including indexed resources", () => {
    const resources = [
      { ...baseResource, name: "users", index: "alice.smith", module: "root_module" },
      { ...baseResource, name: "users", index: "name.surname", module: "root_module" },
    ];
    expect(buildResourceOptions(resources)).toEqual([
      { value: 'random_pet.users["alice.smith"]', label: 'random_pet.users["alice.smith"]' },
      { value: 'random_pet.users["name.surname"]', label: 'random_pet.users["name.surname"]' },
    ]);
  });
});

describe("parseOldState", () => {
  it("correctly extracts index_key from all instances of each resource", () => {
    const rawState = {
      version: 4,
      terraform_version: "1.15.8",
      resources: [
        {
          mode: "managed",
          type: "random_pet",
          name: "user_pet",
          provider: 'provider["registry.terraform.io/hashicorp/random"]',
          instances: [
            { index_key: "alice.smith", attributes: { id: "alice" } },
            { index_key: "bob.jones", attributes: { id: "bob" } },
            { index_key: "name.surname", attributes: { id: "surname" } },
          ],
        },
        {
          mode: "managed",
          type: "terraform_data",
          name: "standalone",
          provider: 'provider["terraform.io/builtin/terraform"]',
          instances: [{ attributes: { id: "single" } }],
        },
      ],
    };

    const result = parseOldState(rawState);
    expect(result.resources).toHaveLength(4);
    expect(result.resources[0]).toMatchObject({
      name: "user_pet",
      type: "random_pet",
      index: "alice.smith",
    });
    expect(result.resources[1]).toMatchObject({
      name: "user_pet",
      type: "random_pet",
      index: "bob.jones",
    });
    expect(result.resources[2]).toMatchObject({
      name: "user_pet",
      type: "random_pet",
      index: "name.surname",
    });
    expect(result.resources[3]).toMatchObject({
      name: "standalone",
      type: "terraform_data",
      index: undefined,
    });
  });
});

describe("parseState", () => {
  it("extracts index field from root_module resources", () => {
    const jsonState = {
      values: {
        root_module: {
          resources: [
            {
              name: "users",
              type: "terraform_data",
              index: "name.surname",
              provider_name: "terraform.io/builtin/terraform",
              values: { id: "1" },
            },
          ],
        },
      },
    };

    const result = parseState(jsonState);
    expect(result.resources).toHaveLength(1);
    expect(result.resources[0]).toMatchObject({
      name: "users",
      type: "terraform_data",
      index: "name.surname",
    });
  });
});

describe("setupWorkspaceIncludes job and history titles", () => {
  const createPayload = (jobVia?: string, historyVia?: string) => ({
    data: {
      attributes: {
        iacType: "terraform",
      },
    },
    included: [
      {
        id: "job-1",
        type: "job",
        attributes: {
          via: jobVia,
          commitId: "abcdef123456",
          createdDate: "2026-09-08T12:00:00Z",
          updatedDate: "2026-09-08T12:05:00Z",
        },
      },
      {
        id: "hist-1",
        type: "history",
        attributes: {
          via: historyVia,
          createdDate: "2026-09-08T11:00:00Z",
        },
      },
    ],
  });

  const runSetup = async (payload: any) => {
    let capturedJobs: any[] = [];
    let capturedHistory: any[] = [];
    let capturedVcsProvider: VcsType | undefined;
    await setupWorkspaceIncludes(
      payload,
      { jobs: true, variables: true, schedule: true },
      () => {},
      (jobs) => {
        capturedJobs = jobs;
      },
      () => {},
      (history) => {
        capturedHistory = history;
      },
      () => {},
      [],
      (vcsProvider) => {
        capturedVcsProvider = vcsProvider;
      },
      () => {},
      "",
      { get: () => Promise.resolve({ data: {} }) },
      () => {},
      () => {},
      () => {},
      () => {},
      () => {},
      () => {},
      () => {},
      "org-1",
      "ws-1"
    );
    return { jobs: capturedJobs, history: capturedHistory, vcsProvider: capturedVcsProvider };
  };

  // Run links are built in this provider's URL scheme, so a workspace without one must not keep the last one's.
  it("reports the workspace's VCS provider, and none for a workspace without a VCS connection", async () => {
    const withVcs = createPayload("UI");
    withVcs.included.push({ id: "vcs-1", type: "vcs", attributes: { vcsType: "GITLAB" } } as never);
    expect((await runSetup(withVcs)).vcsProvider).toBe("GITLAB");
    expect((await runSetup(createPayload("UI"))).vcsProvider).toBe(VcsType.UNKNOWN);
  });

  it("preserves approval details in run history", async () => {
    const payload = createPayload("UI");
    Object.assign(payload.included[0].attributes, {
      approvedBy: "reviewer@example.com",
      approvedAt: "2026-09-08T12:04:00Z",
    });
    const { jobs } = await runSetup(payload);
    expect(jobs[0]).toMatchObject({
      approvedBy: "reviewer@example.com",
      approvedAt: "2026-09-08T12:04:00Z",
    });
  });

  it("generates dynamic Triggered via <Source> titles for non-UI webhook runs", async () => {
    const { jobs, history } = await runSetup(createPayload("Github", "Gitlab"));
    expect(jobs[0].title).toBe("Triggered via GitHub");
    expect(history[0].title).toBe("Triggered via GitLab");
  });

  it("formats Azure DevOps and CLI titles properly", async () => {
    const { jobs, history } = await runSetup(createPayload("AzureDevops", "CLI"));
    expect(jobs[0].title).toBe("Triggered via Azure DevOps");
    expect(history[0].title).toBe("Triggered via CLI");
  });

  it("keeps 'Queue manually using Terraform' for UI runs or undefined via", async () => {
    const { jobs, history } = await runSetup(createPayload("UI", undefined));
    expect(jobs[0].title).toBe("Queue manually using Terraform");
    expect(history[0].title).toBe("Queue manually using Terraform");
  });

  it("uses the job comment as the run title when one is set", async () => {
    const payload = createPayload("UI");
    Object.assign(payload.included[0].attributes, { comments: "  Rotate the database credentials\nTicket OPS-42 " });
    const { jobs } = await runSetup(payload);
    expect(jobs[0].title).toBe("Rotate the database credentials");
  });

  it("falls back to the default title for a blank comment or the CLI marker", async () => {
    const blank = createPayload("UI");
    Object.assign(blank.included[0].attributes, { comments: "   " });
    expect((await runSetup(blank)).jobs[0].title).toBe("Queue manually using Terraform");

    const cli = createPayload("CLI");
    Object.assign(cli.included[0].attributes, { comments: "terraform-cli" });
    expect((await runSetup(cli)).jobs[0].title).toBe("Triggered via CLI");
  });

  it("shows a webhook title that matches the CLI marker", async () => {
    const payload = createPayload("Github");
    Object.assign(payload.included[0].attributes, { comments: "terraform-cli" });
    expect((await runSetup(payload)).jobs[0].title).toBe("terraform-cli");
  });

  it("hides the CLI marker on older jobs without a via", async () => {
    const payload = createPayload("CLI");
    Object.assign(payload.included[0].attributes, { comments: "terraform-cli", via: null });
    expect((await runSetup(payload)).jobs[0].title).toBe("Queue manually using Terraform");
  });

  it("prefers the job comment over the Triggered via title for webhook runs", async () => {
    const payload = createPayload("Github");
    Object.assign(payload.included[0].attributes, { comments: "Deploy release 2.4" });
    const { jobs } = await runSetup(payload);
    expect(jobs[0].title).toBe("Deploy release 2.4");
  });
});

describe("workspacePageRequest", () => {
  const params = (tab: string, runOpen = false) => new URLSearchParams(workspacePageRequest(tab, runOpen).query);
  const includes = (tab: string, runOpen = false) => params(tab, runOpen).get("include")!.split(",");
  const tabs = ["1", "2", "3", "4", "5", "6", "7"];

  it("includes each tab's collections only on the tabs that show them", () => {
    const base = ["history", "vcs", "organization", "project"];
    expect(includes("1")).toEqual(["job", ...base]);
    expect(includes("2")).toEqual(["job", ...base]);
    expect(includes("2", true)).toEqual(base);
    expect(includes("3")).toEqual(base);
    expect(includes("4")).toEqual(["variable", "reference", ...base]);
    expect(includes("5")).toEqual(["schedule", ...base]);
    expect(includes("6")).toEqual(base);
    expect(includes("7")).toEqual(base);
  });

  it("says which collections each request carries", () => {
    expect(workspacePageRequest("1", false)).toMatchObject({ jobs: true, variables: false, schedule: false });
    expect(workspacePageRequest("2", true)).toMatchObject({ jobs: false, variables: false, schedule: false });
    expect(workspacePageRequest("4", false)).toMatchObject({ jobs: false, variables: true, schedule: false });
    expect(workspacePageRequest("5", false)).toMatchObject({ jobs: false, variables: false, schedule: true });
  });

  it("names fields for every included type so none comes back as a bare identifier", () => {
    tabs.forEach((tab) => includes(tab).forEach((type) => expect(params(tab).has(`fields[${type}]`)).toBe(true)));
  });

  it("keeps every workspace attribute and relationship on every tab", () => {
    const workspaceFields = params("1").get("fields[workspace]")!;
    tabs.forEach((tab) => {
      expect(params(tab).get("fields[workspace]")).toBe(workspaceFields);
      includes(tab).forEach((relationship) => expect(workspaceFields.split(",")).toContain(relationship));
    });
  });

  it("never asks for the job fields computed from every step", () => {
    const jobFields = params("1").get("fields[job]")!.split(",");
    expect(jobFields).not.toContain("planDurationMs");
    expect(jobFields).not.toContain("applyDurationMs");
    expect(jobFields).toContain("comments");
  });

  it("asks for all workspace fields, since action scripts may read any of them", () => {
    const allWorkspaceFields = [
      "allowRemoteApply",
      "branch",
      "costCurrency",
      "costUpdatedAt",
      "createdBy",
      "createdDate",
      "currentMonthlyCost",
      "defaultTemplate",
      "deleted",
      "description",
      "driftAdd",
      "driftAutoPaused",
      "driftAutoRemediate",
      "driftChange",
      "driftConsecutiveFailures",
      "driftCron",
      "driftDestroy",
      "driftDetectionEnabled",
      "driftFirstSeen",
      "driftJobId",
      "driftLastChecked",
      "driftScheduleMode",
      "driftStatus",
      "driftTimezone",
      "effectiveAgentId",
      "effectiveExecutionMode",
      "executionMode",
      "folder",
      "globalRemoteState",
      "iacType",
      "inheritAgent",
      "inheritExecutionMode",
      "lastJobDate",
      "lastJobStatus",
      "lockDescription",
      "locked",
      "moduleSshKey",
      "name",
      "policyComplianceStatus",
      "policyHardViolations",
      "policySoftViolations",
      "projectRemoteState",
      "requireApproveToApply",
      "restrictApplyToConfiguredBranch",
      "sharedIds",
      "source",
      "terraformVersion",
      "updatedBy",
      "updatedDate",
      "access",
      "agent",
      "history",
      "job",
      "notificationConfiguration",
      "organization",
      "project",
      "reference",
      "runTriggers",
      "schedule",
      "sourceRunTriggers",
      "ssh",
      "variable",
      "vcs",
      "webhook",
      "workspaceTag",
    ];
    expect(params("1").get("fields[workspace]")!.split(",").sort()).toEqual([...allWorkspaceFields].sort());
  });

  it("asks for the job fields the run list, latest run and drift card show", () => {
    const jobFields = params("1").get("fields[job]")!.split(",");
    ["prNumber", "planAdd", "planChange", "planDestroy", "driftResult"].forEach((field) =>
      expect(jobFields).toContain(field)
    );
  });
});

describe("addsCollection", () => {
  const request = (tab: string, runOpen = false) => workspacePageRequest(tab, runOpen);

  it("is true only when the next request carries a collection the loaded one did not", () => {
    expect(addsCollection(request("2"), request("2", true))).toBe(true);
    expect(addsCollection(request("5"), request("4"))).toBe(true);
    expect(addsCollection(request("2", true), request("2"))).toBe(false);
    expect(addsCollection(request("3"), request("4"))).toBe(false);
    expect(addsCollection(request("1"), request("2"))).toBe(false);
  });
});

describe("setupWorkspaceIncludes on a request without a tab's collections", () => {
  it("keeps the collections it did not load and skips the global variables", async () => {
    const setters = {
      variables: jest.fn(),
      jobs: jest.fn(),
      envVariables: jest.fn(),
      history: jest.fn(),
      schedule: jest.fn(),
      collectionVariables: jest.fn(),
      collectionEnvVariables: jest.fn(),
      globalVariables: jest.fn(),
      globalEnvVariables: jest.fn(),
    };
    const get = jest.fn(() => Promise.resolve({ data: {} }));
    await setupWorkspaceIncludes(
      {
        data: { attributes: { iacType: "terraform" } },
        included: [{ id: "org-1", type: "organization", attributes: { name: "org" } }],
      },
      { jobs: false, variables: false, schedule: false },
      setters.variables,
      setters.jobs,
      setters.envVariables,
      setters.history,
      setters.schedule,
      [],
      () => {},
      () => {},
      "",
      { get },
      () => {},
      () => {},
      () => {},
      setters.collectionVariables,
      setters.collectionEnvVariables,
      setters.globalVariables,
      setters.globalEnvVariables,
      "org-1",
      "ws-1"
    );

    expect(setters.history).toHaveBeenCalledWith([]);
    [
      setters.variables,
      setters.jobs,
      setters.envVariables,
      setters.schedule,
      setters.collectionVariables,
      setters.collectionEnvVariables,
      setters.globalVariables,
      setters.globalEnvVariables,
    ].forEach((setter) => expect(setter).not.toHaveBeenCalled());
    expect(get).not.toHaveBeenCalledWith("/organization/org-1/globalvar");
  });
});
