import axiosInstance from "@/config/axiosConfig";
import quoteRsql from "@/modules/workspaces/utils/quoteRsql";
import { Connection, nestedPages, organizationPages, organizationQuery, page, readPages } from "./projectQuery";
import { getProjectSummary } from "./projectSummaryService";

export type DeletePreflight = {
  /** Null when the team list cannot be read by this caller. */
  teamCount: number | null;
  attachments: { id: string; policySetId: string }[];
  exemptions: { id: string; policySetId: string }[];
  collections: { id: string; name: string; referenceId: string }[];
  defaultTagCount: number;
  /** The reads that failed. While any did, an empty list means nothing is known, not that nothing is attached. */
  failed: ("policy sets" | "variable collections" | "default tags")[];
};

type Link = { id: string };
type Policy = { id: string; attachments: Connection<Link>; exemptions: Connection<Link> };
type LinkedCollection = { id: string; name: string; reference: Connection<Link> };

async function projectPolicies(orgId: string, target: string) {
  const fields = `id ${page("attachments", "id", target)} ${page("exemptions", "id", target)}`;
  const filter = `attachments.${target},exemptions.${target}`;
  const sets = await organizationPages<Policy>(orgId, "policySet", fields, filter);
  const attachments: DeletePreflight["attachments"] = [];
  const exemptions: DeletePreflight["exemptions"] = [];
  for (const set of sets) {
    if (!set.attachments.edges.length && !set.exemptions.edges.length) throw new Error("Missing policy links");
    for (const field of ["attachments", "exemptions"] as const) {
      const links = await nestedPages(orgId, "policySet", set.id, field, "id", target, set[field]);
      const result = field === "attachments" ? attachments : exemptions;
      for (const { id } of links) result.push({ id, policySetId: set.id });
    }
  }
  return { attachments, exemptions };
}

// Unlike the picker, preflight only needs collections already linked to the project.
async function linkedCollections(orgId: string, target: string) {
  const filter = `scope=='PROJECT';${target}`;
  const fields = `id name ${page("reference", "id", filter)}`;
  const collections = await organizationPages<LinkedCollection>(orgId, "collection", fields, `reference.${target}`);
  const result: DeletePreflight["collections"] = [];
  for (const { id, name, reference } of collections) {
    const links = await nestedPages(orgId, "collection", id, "reference", "id", filter, reference);
    if (!links.length) throw new Error("Missing project reference");
    for (const link of links) result.push({ id, name, referenceId: link.id });
  }
  return result;
}

export async function getDeletePreflight(organizationId: string, projectId: string): Promise<DeletePreflight> {
  const target = `project.id==${quoteRsql(projectId)}`;
  const [policies, access, collections, tags] = await Promise.allSettled([
    projectPolicies(organizationId, target),
    getProjectSummary(organizationId, projectId),
    linkedCollections(organizationId, target),
    readPages<Link>(async (after) => {
      const org = await organizationQuery<{ project: Connection<{ projectTag: Connection<Link> }> }>(
        organizationId,
        `project(ids: [${JSON.stringify(projectId)}]) { edges { node { ${page("projectTag", "id", undefined, after)} } } }`
      );
      return org.project.edges[0].node.projectTag;
    }),
  ]);
  const failed: DeletePreflight["failed"] = [];
  if (policies.status === "rejected") failed.push("policy sets");
  if (collections.status === "rejected") failed.push("variable collections");
  if (tags.status === "rejected") failed.push("default tags");
  return {
    failed,
    teamCount: access.status === "fulfilled" && !access.value.isError ? (access.value.data?.teamCount ?? null) : null,
    attachments: policies.status === "fulfilled" ? policies.value.attachments : [],
    exemptions: policies.status === "fulfilled" ? policies.value.exemptions : [],
    collections: collections.status === "fulfilled" ? collections.value : [],
    defaultTagCount: tags.status === "fulfilled" ? tags.value.length : 0,
  };
}

export async function deletePolicyAttachment(policySetId: string, id: string): Promise<void> {
  await axiosInstance.delete(`policy_set/${policySetId}/attachments/${id}`);
}

export async function deletePolicyExemption(id: string): Promise<void> {
  await axiosInstance.delete(`policy_exemption/${id}`);
}
