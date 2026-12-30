import { createContext, useContext } from "react";
import { useNavigate, type NavigateOptions } from "react-router-dom";

/** What a page rendered inside a workspace tab can tell the tab bar, and whether it is the tab on screen. */
export type WorkspaceTab = {
  active: boolean;
  /** Where the visible tab's breadcrumb goes: above the tab bar, so the path reads before the tabs. */
  crumbSlot: HTMLElement | null;
  setTitle: (title: string) => void;
  setManageState: (manageState: boolean) => void;
  /** Opens a page of the section in this tab, on screen or not. Does nothing once the tab is closed. */
  navigate: (to: string, options?: NavigateOptions) => void;
};

export const WorkspaceTabContext = createContext<WorkspaceTab | null>(null);

/** The tab the page is rendered in, or null outside the workspace tabs. */
export const useWorkspaceTab = () => useContext(WorkspaceTabContext);

/**
 * `useNavigate` for a page that navigates when a request finishes: by then another tab can be on screen, and the
 * router's navigate would replace that tab's page. Outside the workspace tabs it is the router's navigate.
 */
export function useTabNavigate(): WorkspaceTab["navigate"] {
  const navigate = useNavigate();
  return useWorkspaceTab()?.navigate ?? navigate;
}
