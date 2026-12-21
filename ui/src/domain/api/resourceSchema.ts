/** The scalar domains that survive JSON serialization plus the shapes of nested values. */
export type Domain =
  | keyof Scalars
  | { readonly datetime: string }
  | { readonly enum: Readonly<Record<string, string>> | readonly string[] }
  | { readonly array: Domain }
  | { readonly map: Domain };

/** Optional means absent on the wire; nullable means present with a JSON null. */
export type FieldSpec = readonly [Domain, ...("nullable" | "optional" | "computed")[]];

/** Keeping the spec on each result lets the same field declaration describe rows and build typed paths. */
export type FieldBuilder<T> = <const S extends FieldSpec>(name: string, ...spec: S) => T & { readonly spec: S };

type Scalars = {
  string: string;
  uuid: string;
  boolean: boolean;
  number: number;
  int32: number;
  int64: number;
  decimal: number;
  unknown: unknown;
};

type WireValue<D> = D extends keyof Scalars
  ? Scalars[D]
  : D extends { datetime: string }
    ? string
    : D extends { enum: infer E extends readonly string[] }
      ? E[number]
      : D extends { enum: infer E }
        ? E[keyof E]
        : D extends { array: infer Item }
          ? WireValue<Item>[]
          : D extends { map: infer Item }
            ? Record<string, WireValue<Item>>
            : never;

type Resource = {
  bind: (...args: never[]) => Record<string, { readonly spec: FieldSpec }>;
  selectOnly: Record<string, FieldSpec>;
};

type BoundSpecs<Fields extends Record<string, { readonly spec: FieldSpec }>> = {
  [K in Exclude<keyof Fields, "id">]: Fields[K]["spec"];
};

type Value<S> = S extends FieldSpec ? WireValue<S[0]> | ("nullable" extends S[number] ? null : never) : never;
type OptionalKeys<F> = {
  [K in keyof F]: F[K] extends FieldSpec ? ("optional" extends F[K][number] ? K : never) : never;
}[keyof F];

type Attributes<F> = { [K in Exclude<keyof F, OptionalKeys<F>>]: Value<F[K]> } & {
  [K in OptionalKeys<F>]?: Value<F[K]>;
};

/** JSON:API carries the identifier outside the attributes object, always as a string. */
export type ResourceAttributes<R extends Resource> = Attributes<BoundSpecs<ReturnType<R["bind"]>> & R["selectOnly"]>;
