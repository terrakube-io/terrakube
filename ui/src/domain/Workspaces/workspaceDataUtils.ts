import { apiUrl } from "@/config/apiUrls";
import { AxiosInstance } from "axios";
import { axiosAuxiliary } from "../../config/axiosConfig";
import { ORGANIZATION_ARCHIVE, WORKSPACE_ARCHIVE } from "../../config/actionTypes";
import {
  FlatJob,
  FlatJobHistory,
  FlatVariable,
  JobVia,
  Resource,
  Schedule,
  Template,
  VcsType,
  StateOutputValue,
  formatJobVia,
} from "../types";
import { getIaCNameById } from "./Workspaces";
import { relativeTime } from "@/modules/utils/dates";

export type StateOutputVariableWithName = { name: string } & StateOutputValue;

// parseState/parseOldState mark root-module resources with module: "root_module" (not a real
// terraform address prefix), while child-module resources carry the module's actual address
// (e.g. "module.foo"). Reconstructs the full terraform resource address either way.
export function getResourceAddress(resource: Resource): string {
  const indexSuffix =
    resource.index !== undefined && resource.index !== null
      ? typeof resource.index === "string"
        ? `["${resource.index}"]`
        : `[${resource.index}]`
      : "";
  const typeAndName = `${resource.type}.${resource.name}${indexSuffix}`;
  return resource.module && resource.module !== "root_module" ? `${resource.module}.${typeAndName}` : typeAndName;
}

// Sorted alphabetically so a dropdown built from these options is browsable, not just
// searchable - state-parse order is otherwise root-module-first then per-module insertion
// order, which is meaningless to a user scanning the list.
export function buildResourceOptions(resources: Resource[]): { value: string; label: string }[] {
  return resources
    .map((resource) => getResourceAddress(resource))
    .sort((a, b) => a.localeCompare(b))
    .map((address) => ({ value: address, label: address }));
}

// Jobs created through the Terraform CLI get this fixed value in comments, so it says nothing about the run.
const CLI_JOB_COMMENT = "terraform-cli";

// A job created through the API can carry a short reason in its comments; use its first line as the run title.
function getJobComment(comments: unknown): string | undefined {
  if (typeof comments !== "string") return undefined;
  const firstLine = comments.trim().split("\n")[0].trim();
  return firstLine && firstLine !== CLI_JOB_COMMENT ? firstLine : undefined;
}

export const include = {
  VARIABLE: "variable",
  JOB: "job",
  HISTORY: "history",
  SCHEDULE: "schedule",
  VCS: "vcs",
  REFERENCE: "reference",
  ORGANIZATION: "organization",
};

// Action scripts get the whole workspace object and may read any of it, so every attribute and relationship stays.
const WORKSPACE_FIELDS =
  "fields[workspace]=allowRemoteApply,branch,costCurrency,costUpdatedAt,createdBy,createdDate,currentMonthlyCost," +
  "defaultTemplate,deleted,description,driftFirstSeen,driftJobId,driftLastChecked,driftStatus,executionMode,folder," +
  "inheritExecutionMode,inheritAgent,effectiveExecutionMode,effectiveAgentId," +
  "globalRemoteState,iacType,lastJobDate,lastJobStatus,lockDescription,locked,moduleSshKey,name," +
  "policyComplianceStatus,policyHardViolations,policySoftViolations,projectRemoteState,requireApproveToApply," +
  "restrictApplyToConfiguredBranch,sharedIds,source,terraformVersion," +
  "updatedBy,updatedDate,access,agent,history,job,notificationConfiguration,organization,project,reference," +
  "runTriggers,schedule,sourceRunTriggers,ssh,variable,vcs,webhook,workspaceTag";

// Without planDurationMs/applyDurationMs, which would load every job's steps.
const JOB_FIELDS =
  "fields[job]=status,via,comments,createdBy,createdDate,updatedDate,commitId,templateReference,approvedBy,approvedAt," +
  "approvalTeam,prCommentError,prNumber,planAdd,planChange,planDestroy,driftResult";

// The header, status strip and rail read these on every tab; the newest history entry also feeds the state preview.
const BASE_INCLUDE = "history,vcs,organization,project";
const BASE_FIELDS = [
  WORKSPACE_FIELDS,
  "fields[history]=jobReference,output,createdBy,createdDate",
  "fields[vcs]=vcsType",
  "fields[organization]=name",
  "fields[project]=name",
];

// Elide returns bare {id, type} for an included type without its own fields[] entry, so every include needs one.
const pageQuery = (include: string, fields: string[]) => [`include=${include}`, ...fields].join("&");

/** One workspace page request, and which of the collections only some tabs show it carries. */
export type WorkspacePageRequest = {
  query: string;
  jobs: boolean;
  variables: boolean;
  schedule: boolean;
};

const BASE_REQUEST: WorkspacePageRequest = {
  query: pageQuery(BASE_INCLUDE, BASE_FIELDS),
  jobs: false,
  variables: false,
  schedule: false,
};

const JOBS_REQUEST: WorkspacePageRequest = {
  ...BASE_REQUEST,
  query: pageQuery(`job,${BASE_INCLUDE}`, [...BASE_FIELDS, JOB_FIELDS]),
  jobs: true,
};

// The page only reads a reference's id, to load that collection's variables.
const VARIABLES_REQUEST: WorkspacePageRequest = {
  ...BASE_REQUEST,
  query: pageQuery(`variable,reference,${BASE_INCLUDE}`, [
    ...BASE_FIELDS,
    "fields[variable]=key,value,category,hcl,sensitive,incomplete,description",
    "fields[reference]=",
  ]),
  variables: true,
};

const SCHEDULES_REQUEST: WorkspacePageRequest = {
  ...BASE_REQUEST,
  query: pageQuery(`schedule,${BASE_INCLUDE}`, [...BASE_FIELDS, "fields[schedule]=cron,templateReference"]),
  schedule: true,
};

/** The workspace page request for a tab; an open run loads its own data, so the Runs tab skips the job list then. */
/** Whether `next` asks for a collection `loaded` did not carry. */
export function addsCollection(next: WorkspacePageRequest, loaded: WorkspacePageRequest): boolean {
  return (next.jobs && !loaded.jobs) || (next.variables && !loaded.variables) || (next.schedule && !loaded.schedule);
}

export function workspacePageRequest(tab: string, runOpen: boolean): WorkspacePageRequest {
  switch (tab) {
    case "1":
      return JOBS_REQUEST;
    case "2":
      return runOpen ? BASE_REQUEST : JOBS_REQUEST;
    case "4":
      return VARIABLES_REQUEST;
    case "5":
      return SCHEDULES_REQUEST;
    default:
      return BASE_REQUEST;
  }
}

export async function setupWorkspaceIncludes(
  data: any,
  request: Pick<WorkspacePageRequest, "jobs" | "variables" | "schedule">,
  setVariables: (val: any[]) => void,
  setJobs: (val: any[]) => void,
  setEnvVariables: (val: any[]) => void,
  setHistory: (val: FlatJobHistory[]) => void,
  setSchedule: (val: any[]) => void,
  templates: Template[],
  setVCSProvider: (val: VcsType) => void,
  setCurrentStateId: (val: string) => void,
  currentStateId: string,
  axiosInstance: any,
  setResources: (val: any[]) => void,
  setOutputs: (val: any[]) => void,
  setContextState: (val: any) => void,
  setCollectionVariables: (val: any[]) => void,
  setCollectionEnvVariables: (val: any[]) => void,
  setGlobalVariables: (val: FlatVariable[]) => void,
  setGlobalEnvVariables: (val: FlatVariable[]) => void
): Promise<void> {
  const variables: FlatVariable[] = [];
  const jobs: FlatJob[] = [];
  const envVariables: FlatVariable[] = [];
  const history: FlatJobHistory[] = [];
  const schedule: Schedule[] = [];
  const collectionVariables: any[] = [];
  const collectionEnvVariables: any[] = [];
  const globalVariables: FlatVariable[] = [];
  const globalEnvVariables: FlatVariable[] = [];
  const includes = data.included ?? [];
  const asyncPromises: Promise<void>[] = [];

  includes.forEach((element: any) => {
    switch (element.type) {
      case include.ORGANIZATION:
        if (!request.variables) break;
        asyncPromises.push(
          axiosInstance.get(`/organization/${element.id}/globalvar`).then((response: any) => {
            const globalVar = response.data.data;
            if (globalVar != null) {
              globalVar.forEach((variableItem: any) => {
                if (variableItem.attributes.category === "ENV") {
                  globalEnvVariables.push({
                    id: variableItem.id,
                    type: variableItem.type,
                    ...variableItem.attributes,
                  });
                } else {
                  globalVariables.push({
                    id: variableItem.id,
                    type: variableItem.type,
                    ...variableItem.attributes,
                  });
                }
              });
            }
          })
        );
        break;
      case include.JOB: {
        const jobVia = element.attributes?.via;
        const isNonUi = jobVia && jobVia !== JobVia.Ui && jobVia !== "UI";
        jobs.push({
          id: element.id,
          title:
            getJobComment(element.attributes?.comments) ??
            (isNonUi
              ? "Triggered via " + formatJobVia(jobVia)
              : "Queue manually using " + getIaCNameById(data?.data?.attributes?.iacType)),
          commitId: element.attributes.commitId,
          stepNumber: element.attributes.stepNumber,
          latestChange: relativeTime(element.attributes.createdDate),
          ...element.attributes,
        });
        break;
      }
      case include.HISTORY: {
        console.log(element);
        const historyVia = element.attributes?.via;
        const isNonUi = historyVia && historyVia !== JobVia.Ui && historyVia !== "UI";
        history.push({
          id: element.id,
          title: isNonUi
            ? "Triggered via " + formatJobVia(historyVia)
            : "Queue manually using " + getIaCNameById(data?.data?.attributes?.iacType),
          relativeDate: relativeTime(element.attributes.createdDate),
          createdDate: element.attributes.createdDate,
          ...element.attributes,
        });
        break;
      }

      case include.SCHEDULE:
        schedule.push({
          id: element.id,
          name: templates?.find((template: Template) => template.id === element.attributes.templateReference)
            ?.attributes?.name,
          ...element.attributes,
        });
        break;
      case include.VCS:
        setVCSProvider(element.attributes.vcsType);
        break;
      case include.VARIABLE:
        if (element.attributes.category == "ENV") {
          envVariables.push({
            id: element.id,
            type: element.type,
            ...element.attributes,
          });
        } else {
          variables.push({
            id: element.id,
            type: element.type,
            ...element.attributes,
          });
        }
        break;
      case include.REFERENCE:
        asyncPromises.push(
          axiosInstance.get(`/reference/${element.id}/collection?include=item`).then((response: any) => {
            const collectionInfo = response.data.data;
            if (response.data.included != null) {
              const items = response.data.included;
              items.forEach((item: any) => {
                item.attributes.priority = collectionInfo.attributes.priority;
                item.attributes.collectionName = collectionInfo.attributes.name;
                if (item.attributes.category === "ENV") {
                  collectionEnvVariables.push({
                    id: item.id,
                    type: item.type,
                    ...item.attributes,
                  });
                } else {
                  collectionVariables.push({
                    id: item.id,
                    type: item.type,
                    ...item.attributes,
                  });
                }
              });
            }
          })
        );
        break;
    }
  });

  await Promise.all(asyncPromises).catch((err) => {
    console.error("Error loading workspace includes:", err);
  });

  const byKey = (a: { key?: string }, b: { key?: string }) =>
    (a.key ?? "").localeCompare(b.key ?? "", undefined, { sensitivity: "base" });

  // A collection the request didn't carry keeps what is on screen.
  if (request.variables) {
    setVariables([...variables].sort(byKey));
    setEnvVariables([...envVariables].sort(byKey));
    setCollectionVariables([...collectionVariables].sort(byKey));
    setCollectionEnvVariables([...collectionEnvVariables].sort(byKey));
    setGlobalVariables([...globalVariables].sort(byKey));
    setGlobalEnvVariables([...globalEnvVariables].sort(byKey));
  }
  if (request.jobs) {
    setJobs(jobs);
  }
  setHistory(history);
  if (request.schedule) {
    setSchedule(schedule);
  }

  // set state data
  const lastState = [...history].sort(
    (a: FlatJobHistory, b: FlatJobHistory) => parseInt(b.jobReference) - parseInt(a.jobReference)
  )[0];
  // reload state only if there is a new version

  if (currentStateId !== lastState?.id) {
    const organizationId = sessionStorage.getItem(ORGANIZATION_ARCHIVE);
    const workspaceId = sessionStorage.getItem(WORKSPACE_ARCHIVE);
    const url = `${apiUrl(
      ""
    )}/access-token/v1/teams/permissions/organization/${organizationId}/workspace/${workspaceId}`;
    axiosInstance
      .get(url)
      .then((response: any) => {
        loadState(
          lastState,
          axiosInstance,
          setOutputs,
          setResources,
          sessionStorage.getItem(WORKSPACE_ARCHIVE)!,
          setContextState,
          response.data.manageState
        );
      })
      .catch((err: any) => {
        console.error("Failed to load workspace permissions for state:", err);
      });
  }
  setCurrentStateId(lastState?.id);
}

export function loadState(
  state: any,
  _axiosInstance: AxiosInstance,
  setOutputs: (val: any) => void,
  setResources: (val: any) => void,
  workspaceId: string,
  setContextState: (val: any) => void,
  manageState: boolean
) {
  if (!state || !manageState) {
    return;
  }

  let currentState;
  const organizationId = sessionStorage.getItem(ORGANIZATION_ARCHIVE);

  // These two reads go straight to object storage (the current state's outputs/resources
  // preview). A transient storage outage must stay local to this preview widget, never trip
  // the application-wide backend-error screen - same reasoning as archived step logs in
  // fetchStepLog.ts. Routed through axiosAuxiliary instead of the caller's axiosInstance.
  axiosAuxiliary
    .get(state.output, { auxClass: "workspace-state-preview" })
    .then((resp) => {
      let result = parseState(resp.data);
      setContextState(resp.data);
      if (result.outputs.length < 1 && result.resources.length < 1) {
        axiosAuxiliary
          .get(
            `${apiUrl("")}/tfstate/v1/organization/${organizationId}/workspace/${workspaceId}/state/terraform.tfstate`,
            { auxClass: "workspace-state-preview" }
          )
          .then((currentStateData) => {
            currentState = currentStateData.data;
            setContextState(currentState);
            result = parseOldState(currentState);

            setResources(result.resources);
            setOutputs(result.outputs);
          })
          .catch(function (error: Error) {
            console.error(error);
          });
      } else {
        setResources(result.resources);
        setOutputs(result.outputs);
      }
    })
    .catch((err) => {
      console.error("Failed to load state data:", err);
    });
}

export function parseState(state: any) {
  let resources: any[] = [];
  const outputs: StateOutputVariableWithName[] = [];

  // parse root outputs
  if (state?.values?.outputs != null) {
    for (const [key, value] of Object.entries(state?.values?.outputs) as [any, any][]) {
      if (typeof value.type === "string") {
        if (value.sensitive) {
          outputs.push({
            name: key,
            type: value.type,
            value: "*****",
          });
        } else {
          outputs.push({
            name: key,
            type: value.type,
            value: value.value,
          });
        }
      } else {
        const jsonObject = JSON.stringify(value.value);
        if (value.sensitive) {
          outputs.push({
            name: key,
            type: "Other type",
            value: "*****",
          });
        } else {
          outputs.push({
            name: key,
            type: "Other type",
            value: jsonObject,
          });
        }
      }
    }
  } else {
    console.log("State has no outputs");
  }

  // parse root module resources
  if (state?.values?.root_module?.resources != null) {
    for (const [_, value] of Object.entries(state?.values?.root_module?.resources) as [any, any][]) {
      resources.push({
        name: value.name,
        type: value.type,
        provider: value.provider_name,
        module: "root_module",
        index: value.index,
        values: value.values,
        depends_on: value.depends_on,
      });
    }
  } else {
    console.log("State has no resources");
  }

  // parse child module resources
  if (state?.values?.root_module?.child_modules?.length > 0) {
    state?.values?.root_module?.child_modules?.forEach((moduleVal: any) => {
      if (moduleVal.resources != null)
        for (const [_, value] of Object.entries(moduleVal.resources) as [any, any][]) {
          resources.push({
            name: value.name,
            type: value.type,
            provider: value.provider_name,
            module: moduleVal.address,
            index: value.index,
            values: value.values,
            depends_on: value.depends_on,
          });
        }

      if (moduleVal.child_modules?.length > 0) {
        resources = parseChildModules(resources, moduleVal.child_modules);
      }
    });
  } else {
    console.log("State has no child modules resources");
  }

  return { resources: resources, outputs: outputs };
}

export function parseOldState(state: any) {
  const resources: any[] = [];
  const outputs = [];
  if (state?.outputs != null) {
    for (const [key, value] of Object.entries(state?.outputs) as [any, any][]) {
      if (typeof value.type === "string") {
        if (value.sensitive) {
          outputs.push({
            name: key,
            type: value.type,
            value: "********",
          });
        } else {
          outputs.push({
            name: key,
            type: value.type,
            value: value.value,
          });
        }
      } else {
        const jsonObject = JSON.stringify(value.value);
        if (value.sensitive) {
          outputs.push({
            name: key,
            type: "Other type",
            value: "********",
          });
        } else {
          outputs.push({
            name: key,
            type: "Other type",
            value: jsonObject,
          });
        }
      }
    }
  } else {
    console.log("State has no outputs");
  }

  console.log("Parsing resources and modules fallback method");
  if (state?.resources != null && state?.resources.length > 0) {
    state?.resources.forEach((value: any) => {
      const moduleName = value.module != null ? value.module : "root_module";
      const provider = value.provider
        ? value.provider.replace('provider["', "").replace("provider[", "").replace('"]', "").replace("]", "")
        : "";
      if (value.instances != null && value.instances.length > 0) {
        value.instances.forEach((instance: any) => {
          resources.push({
            name: value.name,
            type: value.type,
            provider: provider,
            module: moduleName,
            index: instance.index_key,
            values: instance.attributes,
            depends_on: instance.dependencies,
          });
        });
      }
    });
  } else {
    console.log("State has no resources/modules");
  }

  return { resources: resources, outputs: outputs };
}

export function parseChildModules(resources: any, child_modules?: any) {
  child_modules?.forEach((moduleVal: any) => {
    if (moduleVal.resources != null)
      for (const [_, value] of Object.entries(moduleVal.resources) as [any, any][]) {
        resources.push({
          name: value.name,
          type: value.type,
          provider: value.provider_name,
          module: moduleVal.address,
          index: value.index,
          values: value.values,
          depends_on: value.depends_on,
        });
      }

    if (moduleVal.child_modules?.length > 0) {
      resources = parseChildModules(resources, moduleVal.child_modules);
    }
  });

  return resources;
}

export function isValidUrl(source: string): boolean {
  try {
    new URL(source);
    return true;
  } catch {
    return false;
  }
}

export function fixSshURL(source: string) {
  if (source.startsWith("git@")) {
    return source.replace(":", "/").replace("git@", "https://");
  } else {
    return source;
  }
}
