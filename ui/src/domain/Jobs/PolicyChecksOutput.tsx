import { apiUrl } from "@/config/apiUrls";
import React, { useMemo, useState } from "react";
import { Button, Drawer, Empty, Form, Input, Space, Tag, Tooltip, Typography, message, notification } from "antd";
import clsx from "classnames";
import {
  BarsOutlined,
  CheckCircleOutlined,
  CloseCircleOutlined,
  CloseOutlined,
  ExclamationCircleOutlined,
  EyeOutlined,
  FileTextOutlined,
  PlayCircleOutlined,
  SafetyCertificateOutlined,
  SearchOutlined,
  WarningOutlined,
  UnlockOutlined,
  LinkOutlined,
} from "@ant-design/icons";
import axiosInstance, { axiosRegistry, getErrorMessage } from "../../config/axiosConfig";
import { ORGANIZATION_ARCHIVE } from "../../config/actionTypes";
import { PolicyEvaluationContext } from "../types";
import { useOrgPermissions } from "@/modules/permissions/useOrgPermissions";
import { PolicyExemptionModal } from "../Settings/components";
import DeleteConfirmationModal from "@/components/modals/DeleteConfirmationModal/DeleteConfirmationModal";
import "@/modules/workspaces/components/WorkspaceFilter.css";
import "./runTokens.css";
import "./PolicyChecksOutput.css";

const { Text, Paragraph } = Typography;
const { TextArea } = Input;

// eslint-disable-next-line no-control-regex
const ANSI_REGEX = /\u001B\[[0-9;]*m/g;

const formatEnforcementLevel = (level?: string) => {
  if (!level) return "";
  const clean = level.toLowerCase().replace(/[-_]/g, " ");
  return clean.charAt(0).toUpperCase() + clean.slice(1);
};

type FlattenedRule = {
  key: string;
  policySetId?: string;
  policySetName: string;
  enforcementLevel: string;
  ruleId: string;
  address: string;
  resourceAddress?: string | null;
  severityType: "hard" | "soft" | "exempted" | "warning" | "passed";
  message?: string;
  ticketReference?: string;
  justification?: string;
  expiresAt?: string | number;
  suggestedFix?: string;
  logs?: string[];
};

type PolicyFilter = "all" | FlattenedRule["severityType"];

type Props = {
  policyEvaluation?: PolicyEvaluationContext;
  jobId?: string;
  organizationId?: string;
  workspaceId?: string;
  workspaceName?: string;
  status?: string;
  approvalTeam?: string;
  /** The `approveJob` permission of the current user; without it override and discard are disabled. */
  canApprove?: boolean;
  /** True once the evaluation shown has been overridden; no override is offered again. */
  overridden?: boolean;
  onOverrideSuccess?: () => void;
  onRejectSuccess?: () => void;
};

const NO_APPROVE_PERMISSION = "You do not have permission to approve runs on this workspace.";

export const PolicyChecksOutput: React.FC<Props> = ({
  policyEvaluation,
  jobId,
  organizationId,
  workspaceId,
  workspaceName,
  status,
  approvalTeam,
  canApprove = false,
  overridden = false,
  onOverrideSuccess,
  onRejectSuccess,
}) => {
  const [filter, setFilter] = useState<PolicyFilter>("all");
  const [expandedLogs, setExpandedLogs] = useState<Record<string, boolean>>({});
  const [searchQuery, setSearchQuery] = useState("");
  const [overrideDrawerOpen, setOverrideDrawerOpen] = useState(false);
  const [overrideSubmitting, setOverrideSubmitting] = useState(false);
  const [rejectSubmitting, setRejectSubmitting] = useState(false);
  const [discardOpen, setDiscardOpen] = useState(false);
  const [form] = Form.useForm();

  const toggleLogs = (key: string) => {
    setExpandedLogs((prev) => ({
      ...prev,
      [key]: !prev[key],
    }));
  };

  const effectiveOrgId = organizationId || sessionStorage.getItem(ORGANIZATION_ARCHIVE) || "";
  const { permissions: orgPermissions } = useOrgPermissions(effectiveOrgId || undefined);
  const canManagePolicies = orgPermissions.managePolicies;

  const [exemptionModalVisible, setExemptionModalVisible] = useState(false);
  const [selectedExemptionRule, setSelectedExemptionRule] = useState<FlattenedRule | null>(null);

  const exemptionLockedScope = useMemo(
    () => (workspaceId ? { scopeType: "WORKSPACE" as const, workspaceId, workspaceName } : undefined),
    [workspaceId, workspaceName]
  );

  const selectedAddress = selectedExemptionRule?.address.trim();
  const resourceAddress =
    selectedAddress && !["-", "global", "resource", "null"].includes(selectedAddress.toLowerCase())
      ? selectedAddress
      : undefined;
  const exemptionInitialData = useMemo(
    () =>
      selectedExemptionRule
        ? {
            policySetId: selectedExemptionRule.policySetId,
            ruleId: selectedExemptionRule.ruleId,
            scopeType: (workspaceId ? "WORKSPACE" : "ORGANIZATION") as "WORKSPACE" | "ORGANIZATION",
            workspaceId,
            resourceAddress,
            justification: resourceAddress ? `Exemption approved for resource ${resourceAddress}` : "",
          }
        : undefined,
    [selectedExemptionRule, workspaceId, resourceAddress]
  );

  const handleOpenExemptionModal = (rule: FlattenedRule) => {
    setSelectedExemptionRule(rule);
    setExemptionModalVisible(true);
  };

  const handleTriggerEvaluationNow = () => {
    if (!effectiveOrgId || !workspaceId) return;
    const origin = apiUrl("");
    axiosInstance
      .post(`${origin}/policy/v1/organization/${effectiveOrgId}/workspace/${workspaceId}/evaluation`)
      .then(() => {
        message.success("Policy evaluation started");
        if (onOverrideSuccess) onOverrideSuccess();
      })
      .catch((err) => {
        message.error("Failed to trigger evaluation: " + (getErrorMessage(err) || "Unknown error"));
      });
  };

  const handleExemptionSuccess = () => {
    setExemptionModalVisible(false);
    notification.success({
      message: "Exemption created",
      description: (
        <div>
          <div>
            Policy exemption for rule <Text code>{selectedExemptionRule?.ruleId}</Text> was created successfully.
          </div>
          {workspaceId && (
            <div className="policy-notification-action">
              <Button type="primary" size="small" icon={<PlayCircleOutlined />} onClick={handleTriggerEvaluationNow}>
                Evaluate policies now
              </Button>
            </div>
          )}
        </div>
      ),
      duration: 8,
    });
    if (onOverrideSuccess) {
      onOverrideSuccess();
    }
  };

  // Aggregate stats
  const stats = useMemo(() => {
    let passed = policyEvaluation?.passedRules ?? 0;
    let warning = policyEvaluation?.warningRules ?? 0;
    let soft = policyEvaluation?.softMandatoryViolations ?? 0;
    let hard = policyEvaluation?.hardMandatoryViolations ?? 0;
    let exempted = 0;

    if (policyEvaluation?.results) {
      for (const res of policyEvaluation.results) {
        if (res.exemptedViolations) {
          exempted += res.exemptedViolations.length;
        }
        if (!policyEvaluation.hardMandatoryViolations && res.hardMandatoryViolations) {
          hard += res.hardMandatoryViolations;
        }
        if (!policyEvaluation.softMandatoryViolations && res.softMandatoryViolations) {
          soft += res.softMandatoryViolations;
        }
        if (!policyEvaluation.warningRules && res.warningRules) {
          warning += res.warningRules;
        }
        if (!policyEvaluation.passedRules) {
          if (res.passedRules) {
            passed += res.passedRules;
          } else if (res.status?.toUpperCase() === "PASSED") {
            passed += 1;
          }
        }
      }
    }

    return { passed, warning, soft, hard, exempted };
  }, [policyEvaluation]);

  // Flatten all rules
  const allRules = useMemo<FlattenedRule[]>(() => {
    const rules: FlattenedRule[] = [];

    if (policyEvaluation?.results && policyEvaluation.results.length > 0) {
      policyEvaluation.results.forEach((res, pIdx) => {
        const setName = res.policySetName || res.policySetId || "Default Policy Set";
        const enf = res.enforcementLevel || "hard-mandatory";
        const normalizedEnf = enf.toLowerCase().replace(/_/g, "-");

        // Exempted violations
        if (res.exemptedViolations) {
          res.exemptedViolations.forEach((ev, vIdx) => {
            rules.push({
              key: `exempt-${pIdx}-${vIdx}-${ev.ruleId}`,
              policySetId: res.policySetId,
              policySetName: setName,
              enforcementLevel: enf,
              ruleId: ev.ruleId,
              address: ev.address || "-",
              resourceAddress: ev.resourceAddress,
              severityType: "exempted",
              message: ev.message,
              ticketReference: ev.ticketReference,
              justification: ev.justification,
              expiresAt: ev.expiresAt,
              suggestedFix: ev.suggestedFix,
            });
          });
        }

        let warningRulesCountInViolations = 0;

        // Violations and Warnings
        const rawViolations = [...(res.violations || []), ...((res as any).warnings || [])];
        if (rawViolations.length > 0) {
          rawViolations.forEach((v, vIdx) => {
            let sevType: "hard" | "soft" | "warning" = "hard";
            const isWarningStatus = v.status?.toUpperCase() === "WARNING";
            if (isWarningStatus || normalizedEnf === "advisory") {
              sevType = "warning";
              warningRulesCountInViolations++;
            } else if (normalizedEnf === "soft-mandatory") {
              sevType = "soft";
            }

            rules.push({
              key: `violation-${pIdx}-${vIdx}-${v.ruleId}`,
              policySetId: res.policySetId,
              policySetName: setName,
              enforcementLevel: enf,
              ruleId: v.ruleId,
              address: v.address || "-",
              severityType: sevType,
              message: v.message,
              ticketReference: v.ticketReference,
              justification: v.justification,
              expiresAt: v.expiresAt,
              suggestedFix: v.suggestedFix,
            });
          });
        }

        // Passed Policy Check
        const hasViolations =
          rawViolations.length > 0 || (res.hardMandatoryViolations ?? 0) > 0 || (res.softMandatoryViolations ?? 0) > 0;
        const hasWarnings = (res.warningRules ?? 0) > 0 || warningRulesCountInViolations > 0;
        const isCleanPassed =
          res.status?.toUpperCase() === "PASSED" ||
          (!hasViolations &&
            !hasWarnings &&
            ((res.passedRules ?? 0) > 0 || !res.exemptedViolations || res.exemptedViolations.length === 0));

        if (isCleanPassed && !hasViolations && !hasWarnings) {
          rules.push({
            key: `passed-${pIdx}-${res.policySetId || setName}`,
            policySetId: res.policySetId,
            policySetName: setName,
            enforcementLevel: enf,
            ruleId: setName,
            address: "-",
            severityType: "passed",
            message: "Every rule in this policy set passed.",
            logs: res.bufferedLogs,
          });
        }

        // Resilience / Fallback for already-evaluated jobs where warning details weren't saved in violations
        const expectedWarnings = res.warningRules || 0;
        if (expectedWarnings > warningRulesCountInViolations) {
          let extractedFromLogs = 0;
          if (res.bufferedLogs && Array.isArray(res.bufferedLogs)) {
            res.bufferedLogs.forEach((logLine, lIdx) => {
              const cleanLine = logLine.replace(ANSI_REGEX, "").trim();
              const match = cleanLine.match(/\[WARN\]\s+Rule\s+'([^']+)'(?:\s+on\s+'([^']+)')?:\s*(.*)/i);
              if (match) {
                const ruleId = match[1];
                const address = match[2] || "-";
                const msg = match[3];
                if (
                  !rules.some((r) => r.ruleId === ruleId && r.policySetName === setName && r.severityType === "warning")
                ) {
                  rules.push({
                    key: `fallback-warn-${pIdx}-${lIdx}-${ruleId}`,
                    policySetId: res.policySetId,
                    policySetName: setName,
                    enforcementLevel: enf,
                    ruleId: ruleId,
                    address: address,
                    severityType: "warning",
                    message: msg,
                  });
                  extractedFromLogs++;
                }
              }
            });
          }

          if (warningRulesCountInViolations + extractedFromLogs < expectedWarnings) {
            const remaining = expectedWarnings - (warningRulesCountInViolations + extractedFromLogs);
            for (let i = 0; i < remaining; i++) {
              rules.push({
                key: `fallback-placeholder-${pIdx}-${i}`,
                policySetId: res.policySetId,
                policySetName: setName,
                enforcementLevel: enf,
                ruleId: `${setName}_advisory_warning`,
                address: "-",
                severityType: "warning",
                message: "Advisory warning detected during evaluation. See execution logs for details.",
              });
            }
          }
        }
      });
    }

    // Ensure all reported warnings from stats are accounted for
    const currentWarningCount = rules.filter((r) => r.severityType === "warning").length;
    if (stats.warning > currentWarningCount) {
      const missing = stats.warning - currentWarningCount;
      for (let i = 0; i < missing; i++) {
        rules.push({
          key: `root-fallback-warning-${i}`,
          policySetName: "Advisory Policies",
          enforcementLevel: "advisory",
          ruleId: `advisory_warning_${i + 1}`,
          address: "-",
          severityType: "warning",
          message: "Advisory warning detected during evaluation.",
        });
      }
    }

    // Ensure all reported passed rules from stats are accounted for
    const currentPassedCount = rules.filter((r) => r.severityType === "passed").length;
    if (stats.passed > currentPassedCount) {
      const missing = stats.passed - currentPassedCount;
      for (let i = 0; i < missing; i++) {
        rules.push({
          key: `root-fallback-passed-${i}`,
          policySetName: `Policy Set ${i + 1}`,
          enforcementLevel: "hard-mandatory",
          ruleId: `policy_passed_${i + 1}`,
          address: "-",
          severityType: "passed",
          message: "Every rule in this policy set passed.",
        });
      }
    }

    return rules;
  }, [policyEvaluation, stats.warning, stats.passed]);

  // Filtered rules
  const filteredRules = useMemo(() => {
    return allRules.filter((rule) => {
      if (filter !== "all" && rule.severityType !== filter) return false;

      if (searchQuery.trim()) {
        const q = searchQuery.toLowerCase();
        return (
          rule.ruleId.toLowerCase().includes(q) ||
          rule.address.toLowerCase().includes(q) ||
          rule.policySetName.toLowerCase().includes(q) ||
          (rule.message && rule.message.toLowerCase().includes(q)) ||
          (rule.ticketReference && rule.ticketReference.toLowerCase().includes(q))
        );
      }

      return true;
    });
  }, [allRules, filter, searchQuery]);

  const handleDeepLinkToResource = (address: string, source: HTMLElement) => {
    if (!address || address === "-") return;
    const cleanAddress = address.replace(/^`+|`+$/g, "");
    // Look only in this run: a hidden workspace tab can hold another run with the same address.
    const planRows = source.closest(".run-detail")?.querySelectorAll<HTMLElement>("[data-resource-address]") ?? [];
    // Compare the attribute directly: for_each keys put quotes in the address,
    // which would break a CSS attribute selector.
    const target = Array.from(planRows).find((el) => el.getAttribute("data-resource-address") === cleanAddress);

    if (target) {
      target.scrollIntoView({ behavior: "smooth", block: "center" });
      target.classList.add("highlight-resource");
      setTimeout(() => target.classList.remove("highlight-resource"), 2000);
    } else {
      message.info(`Open the plan step to see ${cleanAddress} in the plan diff`);
    }
  };

  const handleOverrideSubmit = async (values: { justification: string }) => {
    setOverrideSubmitting(true);
    try {
      const orgId = organizationId || sessionStorage.getItem(ORGANIZATION_ARCHIVE);

      // 1. Try to record policy check override in Remote TFE API if policy checks exist
      try {
        const runChecksRes = await axiosRegistry.get(`/remote/tfe/v2/runs/${jobId}/policy-checks`);
        const checks = runChecksRes?.data?.data;
        if (Array.isArray(checks)) {
          for (const check of checks) {
            if (check.id) {
              await axiosRegistry
                .post(`/remote/tfe/v2/policy-checks/${check.id}/actions/override`, {
                  justification: values.justification,
                })
                .catch(() => {
                  // Ignore individual check override failure if already overridden or not supported
                });
            }
          }
        }
      } catch {
        // Non-fatal if Remote TFE policy check endpoint is unavailable
      }

      // 2. Approve the job with Elide JSON:API headers so execution proceeds to Apply
      if (orgId) {
        const approveBody = {
          data: {
            type: "job",
            id: jobId,
            attributes: {
              status: "approved",
            },
          },
        };

        await axiosInstance.patch(`organization/${orgId}/job/${jobId}`, approveBody, {
          headers: {
            "Content-Type": "application/vnd.api+json",
          },
        });
      }

      message.success("Policy override recorded and run approved");
      setOverrideDrawerOpen(false);
      form.resetFields();
      if (onOverrideSuccess) {
        onOverrideSuccess();
      }
    } catch (err: any) {
      message.error(getErrorMessage(err) || "Failed to submit override");
    } finally {
      setOverrideSubmitting(false);
    }
  };

  const handleRejectSubmit = async () => {
    setRejectSubmitting(true);
    try {
      const orgId = organizationId || sessionStorage.getItem(ORGANIZATION_ARCHIVE);
      const justification = form.getFieldValue("justification");

      if (orgId && jobId) {
        const rejectBody: { data: { type: string; id: string; attributes: Record<string, any> } } = {
          data: {
            type: "job",
            id: jobId,
            attributes: {
              status: "rejected",
            },
          },
        };

        if (justification) {
          rejectBody.data.attributes.comments = justification;
        }

        await axiosInstance.patch(`organization/${orgId}/job/${jobId}`, rejectBody, {
          headers: {
            "Content-Type": "application/vnd.api+json",
          },
        });
      }

      message.success("Run discarded because of policy violations");
      setOverrideDrawerOpen(false);
      form.resetFields();
      if (onOverrideSuccess) {
        onOverrideSuccess();
      }
      if (onRejectSuccess) {
        onRejectSuccess();
      }
    } catch (err: any) {
      message.error(getErrorMessage(err) || "Failed to reject run");
    } finally {
      setRejectSubmitting(false);
    }
  };

  const renderExpirationBadge = (expiresAt?: string | number) => {
    if (!expiresAt) return null;
    try {
      const expDate = new Date(expiresAt);
      const now = new Date();
      const diffMs = expDate.getTime() - now.getTime();
      const diffDays = Math.ceil(diffMs / (1000 * 60 * 60 * 24));
      const formattedDate = !isNaN(expDate.getTime())
        ? expDate.toISOString().slice(0, 10)
        : String(expiresAt).slice(0, 10);

      let countdownText = "";
      if (diffDays < 0) {
        countdownText = "Expired";
      } else if (diffDays === 0) {
        countdownText = "Expires today";
      } else {
        countdownText = `${diffDays} days remaining`;
      }

      return (
        <Tag color={diffDays < 7 ? "warning" : undefined}>
          Expires {formattedDate} ({countdownText})
        </Tag>
      );
    } catch {
      const fallbackStr = String(expiresAt || "").slice(0, 10);
      return <Tag>Expires {fallbackStr}</Tag>;
    }
  };

  const hasSoftViolations = stats.soft > 0;
  const isWaitingApproval = status === "waitingApproval" || status === undefined;
  // An overridden evaluation stays overridden at every later approval gate of the run (a TCL
  // approval step after the plan), where the soft violations are still listed here.
  const canOverride = hasSoftViolations && isWaitingApproval && !overridden;

  // Results with nothing in them stay out of the way; "All" and the selected one always show.
  const chips: { key: PolicyFilter; label: string; icon: React.ReactNode; count: number }[] = [
    { key: "all", label: "All", icon: <BarsOutlined aria-hidden />, count: allRules.length },
    { key: "passed", label: "Passed", icon: <CheckCircleOutlined aria-hidden />, count: stats.passed },
    { key: "hard", label: "Hard mandatory", icon: <CloseCircleOutlined aria-hidden />, count: stats.hard },
    { key: "soft", label: "Soft mandatory", icon: <ExclamationCircleOutlined aria-hidden />, count: stats.soft },
    { key: "warning", label: "Advisory", icon: <WarningOutlined aria-hidden />, count: stats.warning },
    { key: "exempted", label: "Exempted", icon: <SafetyCertificateOutlined aria-hidden />, count: stats.exempted },
  ];

  return (
    <div className="policy-checks">
      {overridden && hasSoftViolations && (
        <div className="policy-checks-decision" role="status" data-testid="policy-overridden-note">
          <span>
            <strong>Overridden.</strong> The soft-mandatory violations of this evaluation were overridden; the run can
            continue without another policy override.
          </span>
        </div>
      )}
      {canOverride && (
        <div className="policy-checks-decision" role="region" aria-label="Policy decision">
          <span>
            <strong>Soft-mandatory policies failed.</strong>{" "}
            {approvalTeam ? (
              <>
                Someone from <strong>{approvalTeam}</strong> can override them with a justification
              </>
            ) : (
              "An authorized team can override them with a justification"
            )}
            , or discard the run.
          </span>
          <Space wrap>
            <Tooltip title={canApprove ? undefined : NO_APPROVE_PERMISSION}>
              <span>
                <Button
                  type="primary"
                  icon={<UnlockOutlined />}
                  disabled={!canApprove}
                  onClick={() => setOverrideDrawerOpen(true)}
                  data-testid="override-button"
                >
                  Override policy checks
                </Button>
              </span>
            </Tooltip>
            <Tooltip title={canApprove ? undefined : NO_APPROVE_PERMISSION}>
              <span>
                <Button
                  danger
                  icon={<CloseOutlined />}
                  disabled={!canApprove}
                  loading={rejectSubmitting}
                  onClick={() => setDiscardOpen(true)}
                  data-testid="reject-button"
                >
                  Discard run
                </Button>
              </span>
            </Tooltip>
          </Space>
        </div>
      )}

      <div className="policy-checks-toolbar">
        <div className="workspace-status-pills" role="group" aria-label="Filter by result">
          {chips
            .filter((chip) => chip.key === "all" || chip.key === filter || chip.count > 0)
            .map((chip) => (
              <button
                key={chip.key}
                type="button"
                aria-pressed={filter === chip.key}
                data-severity={chip.key}
                data-testid={chip.key === "all" ? undefined : `pill-${chip.key}`}
                className={clsx("workspace-status-pill", { "workspace-status-pill--active": filter === chip.key })}
                onClick={() => setFilter((prev) => (prev === chip.key ? "all" : chip.key))}
              >
                {chip.icon}
                {chip.label}
                <span className="workspace-status-count">{chip.count}</span>
              </button>
            ))}
        </div>
        <Input
          aria-label="Search policy results"
          placeholder="Filter by rule, resource or ticket"
          prefix={<SearchOutlined />}
          allowClear
          value={searchQuery}
          onChange={(e) => setSearchQuery(e.target.value)}
          className="policy-checks-search"
        />
      </div>

      {filteredRules.length > 0 ? (
        <ul className="policy-rule-list">
          {filteredRules.map((rule) => {
            const isLogsExpanded = Boolean(expandedLogs[rule.key]);
            const hasAddress = Boolean(rule.address) && rule.address !== "-";
            const isViolation = rule.severityType === "hard" || rule.severityType === "soft";

            return (
              <li
                key={rule.key}
                className={`policy-rule-card policy-rule-card--${rule.severityType}`}
                data-testid="rule-card"
              >
                <div className="policy-rule-header">
                  <div className="policy-rule-name">
                    <code className="policy-rule-id">{rule.ruleId}</code>
                    {rule.policySetName && rule.policySetName !== rule.ruleId && (
                      <span className="policy-rule-set">{rule.policySetName}</span>
                    )}
                  </div>
                  <Space size={4}>
                    {rule.severityType === "hard" && (
                      <Tag color="error" icon={<CloseCircleOutlined />}>
                        Hard mandatory
                      </Tag>
                    )}
                    {rule.severityType === "soft" && (
                      <Tag color="warning" icon={<ExclamationCircleOutlined />}>
                        Soft mandatory
                      </Tag>
                    )}
                    {rule.severityType === "exempted" && <Tag icon={<SafetyCertificateOutlined />}>Exempted</Tag>}
                    {rule.severityType === "warning" && <Tag icon={<WarningOutlined />}>Advisory</Tag>}
                    {rule.severityType === "passed" && (
                      <>
                        {rule.enforcementLevel && <Tag>{formatEnforcementLevel(rule.enforcementLevel)}</Tag>}
                        <Tag color="success" icon={<CheckCircleOutlined />}>
                          Passed
                        </Tag>
                      </>
                    )}
                  </Space>
                </div>

                {(hasAddress || isViolation) && (
                  <div className="policy-resource-row">
                    {hasAddress ? <code className="policy-resource-address">{rule.address}</code> : <span />}
                    <Space size={8} wrap>
                      {hasAddress && (
                        <Button
                          type="link"
                          size="small"
                          icon={<EyeOutlined />}
                          onClick={(event) => handleDeepLinkToResource(rule.address, event.currentTarget)}
                          data-testid={`deep-link-${rule.ruleId}`}
                        >
                          View in plan diff
                        </Button>
                      )}
                      {isViolation && (
                        <Tooltip
                          title={
                            !canManagePolicies ? "Adding an exemption needs the manage policies permission" : undefined
                          }
                        >
                          <span>
                            <Button
                              type="link"
                              size="small"
                              icon={<SafetyCertificateOutlined />}
                              onClick={() => handleOpenExemptionModal(rule)}
                              disabled={!canManagePolicies}
                              data-testid={`add-exemption-${rule.ruleId}`}
                            >
                              Add exemption
                            </Button>
                          </span>
                        </Tooltip>
                      )}
                    </Space>
                  </div>
                )}

                {rule.severityType === "exempted" && (
                  <div className="policy-exemption" data-testid="exemption-card">
                    <div className="policy-exemption-title">
                      <SafetyCertificateOutlined aria-hidden />
                      <span>Active policy exemption</span>
                      {rule.ticketReference && <Tag icon={<LinkOutlined />}>Ticket: {rule.ticketReference}</Tag>}
                      {renderExpirationBadge(rule.expiresAt)}
                    </div>
                    <p className="policy-exemption-details">{rule.resourceAddress || "All resources"}</p>
                    {rule.justification && (
                      <p className="policy-exemption-details">&ldquo;{rule.justification}&rdquo;</p>
                    )}
                  </div>
                )}

                {rule.message && <p className="policy-message">{rule.message}</p>}

                {rule.logs && rule.logs.length > 0 && (
                  <div className="policy-logs">
                    <Button
                      type="link"
                      size="small"
                      icon={<FileTextOutlined />}
                      onClick={() => toggleLogs(rule.key)}
                      aria-expanded={isLogsExpanded}
                      data-testid={`toggle-logs-${rule.ruleId}`}
                    >
                      {isLogsExpanded ? "Hide execution logs" : "View execution logs"}
                    </Button>
                    {isLogsExpanded && (
                      <pre className="policy-logs-content" data-testid={`logs-content-${rule.ruleId}`}>
                        {rule.logs.map((line, idx) => (
                          <div key={idx}>{line.replace(ANSI_REGEX, "")}</div>
                        ))}
                      </pre>
                    )}
                  </div>
                )}

                {rule.suggestedFix && (
                  <p className="policy-suggested-fix">
                    <strong>Suggested fix:</strong> {rule.suggestedFix}
                  </p>
                )}
              </li>
            );
          })}
        </ul>
      ) : (
        <Empty
          image={Empty.PRESENTED_IMAGE_SIMPLE}
          description={
            allRules.length === 0
              ? "All policy checks passed with no violations or warnings."
              : "No policy results match your filter."
          }
        />
      )}

      <Drawer
        title="Override soft-mandatory policy checks"
        placement="right"
        width={580}
        onClose={() => setOverrideDrawerOpen(false)}
        open={overrideDrawerOpen}
      >
        <Paragraph>
          The run continues to apply once you approve. Your justification is recorded with the run so the{" "}
          {approvalTeam ? <strong>{approvalTeam}</strong> : "override"} team can audit it later.
        </Paragraph>

        <Form form={form} layout="vertical" requiredMark={false} onFinish={handleOverrideSubmit}>
          <Form.Item
            name="justification"
            label="Justification"
            rules={[{ required: true, message: "Explain why this run may proceed" }]}
          >
            <TextArea rows={4} placeholder="E.g. Approved by SecOps for emergency mitigation (ticket SEC-9102)" />
          </Form.Item>

          <Space wrap>
            <Button type="primary" htmlType="submit" loading={overrideSubmitting} data-testid="submit-override-btn">
              Approve and apply
            </Button>
            <Button
              danger
              loading={rejectSubmitting}
              onClick={() => setDiscardOpen(true)}
              data-testid="reject-override-btn"
            >
              Discard run
            </Button>
          </Space>
        </Form>
      </Drawer>

      <DeleteConfirmationModal
        open={discardOpen}
        title="Discard this run?"
        message="The plan is not applied and the run is marked as discarded. Your infrastructure stays as it is."
        okText="Discard run"
        confirmLoading={rejectSubmitting}
        onConfirm={() => {
          setDiscardOpen(false);
          void handleRejectSubmit();
        }}
        onCancel={() => setDiscardOpen(false)}
      />

      {effectiveOrgId && (
        <PolicyExemptionModal
          visible={exemptionModalVisible}
          mode="create"
          organizationId={effectiveOrgId}
          lockedScope={exemptionLockedScope}
          initialData={exemptionInitialData}
          onCancel={() => setExemptionModalVisible(false)}
          onSuccess={handleExemptionSuccess}
        />
      )}
    </div>
  );
};
