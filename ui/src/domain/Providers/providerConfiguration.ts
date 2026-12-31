import { REGISTRY_ADDRESS_MISSING, registryHostname } from "../Modules/registryHelpers";

export function providerAddressHint(organizationName: string) {
  return organizationName
    ? REGISTRY_ADDRESS_MISSING
    : "The provider address will appear once the organization name loads.";
}

export function providerConfiguration(organizationName: string, name: string | undefined, version?: string) {
  const host = registryHostname("");
  if (!host || !organizationName || !name) return;

  // A provider type can start with a digit, but its local HCL identifier cannot.
  const localName = /^\d/.test(name) ? `provider-${name}` : name;
  const address = `${host}/${organizationName.toLowerCase()}/${name}`;
  const snippet = `terraform {
  required_providers {
    ${localName} = {
      source  = "${address}"${version ? `\n      version = "${version}"` : ""}
    }
  }
}`;
  return { address, snippet };
}
