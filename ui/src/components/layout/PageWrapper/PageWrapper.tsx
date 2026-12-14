import { ErrorInformation } from "@/modules/api/types";
import { Breadcrumb, Typography, Flex, Layout, Skeleton, Spin } from "antd";
import { ErrorState } from "@/components/feedback/ErrorState";
import "./PageWrapper.css";
import { NavLink, useLocation } from "react-router-dom";
import { useEffect } from "react";
import { createPortal } from "react-dom";
import clsx from "classnames";
import { getOrgIdFromPathname } from "@/config/orgId";
import { useOrganizationName } from "@/hooks/useOrganizationName";
import { useWorkspaceTab } from "@/modules/workspaces/tabs/WorkspaceTabContext";

const { Content } = Layout;

export type PageWidth = "fluid" | "full" | "reading" | "form";

type Props = {
  title: string;
  subTitle?: string;
  children: any;
  error?: ErrorInformation | string;
  loading?: boolean;
  loadingText?: string;
  /** On organization URLs the first crumb is the organization: its label is resolved from the id in the URL. */
  breadcrumbs?: {
    label: string;
    path?: string;
    mask?: string;
  }[];
  actions?: React.ReactNode;
  width?: PageWidth;
  showTitle?: boolean;
};

export default function PageWrapper({
  children,
  error,
  loading,
  loadingText,
  title,
  subTitle,
  breadcrumbs,
  actions,
  width = "fluid",
  showTitle = true,
}: Props) {
  const orgId = getOrgIdFromPathname(useLocation().pathname);
  const orgName = useOrganizationName(orgId);
  // In a workspace tab, only the tab on screen names the browser tab and shows its path, above the tab bar.
  const tab = useWorkspaceTab();
  const onScreen = tab?.active ?? true;

  useEffect(() => {
    if (!onScreen) return;
    document.title = title ? `${title} · Terrakube` : "Terrakube";
    return () => {
      document.title = "Terrakube";
    };
  }, [title, onScreen]);

  useEffect(() => {
    tab?.setTitle(title);
  }, [tab, title]);

  const errorInfo: ErrorInformation | undefined =
    typeof error === "string" ? { title: "Something went wrong", message: error } : error;

  const crumbs = breadcrumbs && (
    <Breadcrumb
      className="page-wrapper-crumbs"
      items={breadcrumbs.map((bc, index) => {
        const isOrgCrumb = orgId && index === 0;
        if (isOrgCrumb && !orgName) {
          return {
            key: "organization",
            title: <Skeleton.Input active size="small" className="page-wrapper-crumb-skeleton" />,
          };
        }
        const label = isOrgCrumb ? orgName! : bc.label;
        return {
          // Two crumbs can link to the same page (the organization and "Workspaces" both open the list).
          key: `${index}:${bc.path ?? label}`,
          title: bc.path ? (
            <NavLink to={bc.path} mask={bc.mask}>
              {label}
            </NavLink>
          ) : (
            label
          ),
        };
      })}
    />
  );

  return (
    <Content className="page-wrapper">
      {/* In a tab, nothing until the slot above the tab bar exists, so the path never shows below the tabs. */}
      {breadcrumbs && onScreen && (tab ? tab.crumbSlot && createPortal(crumbs, tab.crumbSlot) : crumbs)}
      <div className="page-wrapper-content">
        <div className={clsx("page-wrapper-inner", `page-wrapper-inner-${width}`)}>
          {(showTitle || actions) && (
            <Flex justify="space-between" flex={1} wrap>
              <div>
                {showTitle && <Typography.Title className="page-wrapper-title">{title}</Typography.Title>}
                {showTitle && subTitle && <Typography.Text type="secondary">{subTitle}</Typography.Text>}
              </div>
              {actions && <div className="page-wrapper-actions">{actions}</div>}
            </Flex>
          )}

          {errorInfo && (
            <ErrorState title={errorInfo.title} message={errorInfo.message} onRetry={() => window.location.reload()} />
          )}

          {loading ? (
            <Flex align="center" className="page-wrapper-loader" vertical gap="middle">
              <Spin size="large" />
              <Typography.Text>{loadingText || "Loading..."}</Typography.Text>
            </Flex>
          ) : (
            !errorInfo && children
          )}
        </div>
      </div>
    </Content>
  );
}
