import { registryHostname } from "../Modules/registryHelpers";

export function providerConfiguration(organizationName: string, name: string | undefined, version?: string) {
  if (!organizationName || !name) return;

  // A provider type can start with a digit, but its local HCL identifier cannot.
  const localName = /^\d/.test(name) ? `provider-${name}` : name;
  const address = `${registryHostname()}/${organizationName.toLowerCase()}/${name}`;
  const snippet = `terraform {
  required_providers {
    ${localName} = {
      source  = "${address}"${version ? `\n      version = "${version}"` : ""}
    }
  }
}`;
  return { address, snippet };
}
