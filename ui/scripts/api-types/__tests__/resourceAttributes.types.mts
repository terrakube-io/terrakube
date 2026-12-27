// Compile-time checks run by tsconfig.node.json; the runtime schema is exercised in committedTypes.test.mts.
import type { AttributeName } from "../../../src/domain/api/schemaTypes.ts";
import type { ResourceAttributes } from "../../../src/domain/api/resourceSchema.ts";
import type {
  API_FIELDS,
  ApiAttributes,
  ApiTypeName,
  JobStatus,
  NotificationEventType,
} from "../../../src/domain/generated/apiResources.ts";

type Equal<A, B> = (<T>() => T extends A ? 1 : 2) extends <T>() => T extends B ? 1 : 2 ? true : false;
type Expect<T extends true> = T;

type Schema = typeof API_FIELDS;
type AttributeKeys<N extends ApiTypeName> =
  Exclude<keyof ReturnType<Schema[N]["bind"]>, "id"> | keyof Schema[N]["selectOnly"];
type MatchingKeys = { [N in ApiTypeName]: Equal<keyof ApiAttributes[N], AttributeKeys<N>> };

/** Every response includes select-only attributes and excludes the JSON:API identifier. */
export type AttributeKeyChecks = [
  Expect<MatchingKeys[ApiTypeName]>,
  Expect<Equal<AttributeName<"job" | "workspace">, keyof ApiAttributes["job"] | keyof ApiAttributes["workspace"]>>,
];

type Nested = ResourceAttributes<{
  bind: () => { id: { spec: ["uuid"] } };
  selectOnly: {
    history: [{ map: { array: { enum: ["pending", "done"] } } }, "optional"];
    counts: [{ array: { map: "int64" } }, "nullable"];
    payload: ["unknown"];
  };
}>;

/** Nested domains retain their element types without changing the outer property's flags. */
export type NestedChecks = [
  Expect<Equal<Nested["history"], Record<string, ("pending" | "done")[]> | undefined>>,
  Expect<Equal<Nested["counts"], Record<string, number>[] | null>>,
  Expect<Equal<Nested["payload"], unknown>>,
];

type JobFields = {
  status: JobStatus;
  createdDate: string | null;
  output?: string | null;
  planChanges: boolean;
  planDurationMs: number | null;
  targetAddrs: string[] | null;
  variables?: Record<string, string> | null;
};

/** Check the derived wire types, including the distinction between optional and required nullable properties. */
export type JobAttributeChecks = [
  Expect<Equal<typeof JobStatus.pending, "pending">>,
  Expect<Equal<Pick<ApiAttributes["job"], keyof JobFields>, JobFields>>,
];

export type NotificationTriggerChecks = Expect<
  Equal<
    Pick<ApiAttributes["notification_trigger"], "eventType" | "jobStatus">,
    { eventType: NotificationEventType; jobStatus: JobStatus | null }
  >
>;
