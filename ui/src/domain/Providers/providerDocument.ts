import { isAxiosError, type AxiosInstance, type AxiosRequestConfig } from "axios";

type Fields = Record<string, string>;

function unsupportedProviderFields(error: unknown, current: Fields, legacy: Fields) {
  if (!isAxiosError<{ errors?: { detail?: string }[] }>(error)) return false;
  if (error.config?.method !== "get" || error.response?.status !== 400) return false;
  const errors = error.response.data?.errors;
  if (!Array.isArray(errors) || errors.length !== 1) return false;
  const detail = errors[0]?.detail;
  if (typeof detail !== "string") return false;
  const fields = /^Invalid value: (provider|version|implementation) does not contain the fields: \[([^\]]+)\]$/;
  const match = fields.exec(detail);
  if (!match) return false;

  const key = `fields[${match[1]}]`;
  const requested = current[key]?.split(",");
  const required = legacy[key]?.split(",");
  return match[2].split(", ").every((name) => requested?.includes(name) && !required?.includes(name));
}

// Older APIs predate hosted providers. Keep the same permissions, client and cancellation
// signal on the single retry. Sparse fields keep imported platform keys out of the response.
export async function readProviderDocument<T>(
  client: AxiosInstance,
  path: string,
  config: AxiosRequestConfig,
  current: Fields,
  legacy: Fields
) {
  try {
    return await client.get<T>(path, { ...config, params: current });
  } catch (error) {
    if (config.signal?.aborted || !unsupportedProviderFields(error, current, legacy)) throw error;
    return client.get<T>(path, { ...config, params: legacy });
  }
}
