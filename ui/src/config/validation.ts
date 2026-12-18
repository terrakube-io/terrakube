import type { Rule } from "antd/es/form";

export const organizationNameRules: Rule[] = [
  { required: true, message: "This field is required!" },
  { max: 32, message: "Organization name must be 32 characters or fewer." },
  { pattern: /^[A-Za-z0-9_-]+$/, message: "Only letters, numbers, hyphens, and underscores are allowed!" },
];

export const PROJECT_NAME_PATTERN = /^[A-Za-z0-9_-](?:[A-Za-z0-9 _-]*[A-Za-z0-9_-])?$/;

export const projectNameRules: Rule[] = [
  { required: true, message: "Name is required" },
  { max: 256, message: "Project name must be 256 characters or fewer" },
  {
    pattern: PROJECT_NAME_PATTERN,
    message:
      "Only letters, numbers, spaces, hyphens, and underscores are allowed, and it must not start or end with a space.",
  },
];
