import { createContext, useContext } from "react";

/** What a page rendered inside a workspace tab can tell the tab bar, and whether it is the tab on screen. */
export type WorkspaceTab = {
  active: boolean;
  /** Where the visible tab's breadcrumb goes: above the tab bar, so the path reads before the tabs. */
  crumbSlot: HTMLElement | null;
  setTitle: (title: string) => void;
  setManageState: (manageState: boolean) => void;
};

export const WorkspaceTabContext = createContext<WorkspaceTab | null>(null);

/** The tab the page is rendered in, or null outside the workspace tabs. */
export const useWorkspaceTab = () => useContext(WorkspaceTabContext);
