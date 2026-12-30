import { useAuth } from "@/config/authConfig";

/** A subject identifies one account only within its issuer. Never adopt unowned browser data. */
export function useBrowserAccount(): string | undefined {
  const { isAuthenticated, user } = useAuth();
  const { iss, sub } = user?.profile ?? {};
  if (!isAuthenticated || typeof iss !== "string" || !iss.trim() || typeof sub !== "string" || !sub.trim()) return;
  return JSON.stringify([iss, sub]);
}
