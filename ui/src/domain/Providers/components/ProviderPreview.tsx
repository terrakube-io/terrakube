import { CopyOutlined } from "@ant-design/icons";
import { Button, Flex, Input, message, Typography } from "antd";
import { useId } from "react";
import { copyValue } from "@/modules/utils/clipboard";
import { isPreviewBaseVersion, isPreviewCommit, isPreviewLabel } from "@/modules/utils/previewVersion";
import { releaseFileName } from "../releaseFiles";

export type PreviewFields = { base: string; label: string; commit: string };

const fields = [
  {
    key: "base",
    name: "Base version",
    example: "1.2.0",
    valid: isPreviewBaseVersion,
    error: "Use X.Y.Z with up to nine digits per number and no leading zeros.",
  },
  {
    key: "label",
    name: "Preview label",
    example: "pr42",
    valid: isPreviewLabel,
    error: "Use up to 24 lowercase letters, digits or hyphens. Start with a letter and end with a letter or digit.",
  },
  {
    key: "commit",
    name: "Reviewed commit SHA",
    example: "40 lowercase hexadecimal characters",
    valid: isPreviewCommit,
    error: "Paste the full 40-character lowercase Git SHA.",
  },
] as const;

type Props = {
  providerName: string;
  fields: PreviewFields;
  version?: string;
  onChange: (value: PreviewFields) => void;
};

const copy = (text: string, description: string) =>
  copyValue(text).then(
    () => message.success(`${description} copied`),
    () => message.error(`Could not copy the ${description.toLowerCase()}`)
  );

export default function ProviderPreview({ providerName, fields: values, version, onChange }: Props) {
  const id = useId();
  const filenames =
    version &&
    ["SHA256SUMS", "SHA256SUMS.sig", "manifest.json", "linux_amd64.zip"]
      .map((suffix) => releaseFileName(providerName, version, suffix))
      .join("\n");
  const tooLong = !version && fields.every(({ key, valid }) => valid(values[key]));

  return (
    <Flex vertical gap={12} className="hosted-preview">
      <Typography.Text type="secondary">
        Have CI check out the reviewed commit, build this version and sign the checksums. Terrakube verifies the
        signature and package hashes. The short commit ID is a label.
      </Typography.Text>
      <div className="hosted-preview-fields">
        {fields.map(({ key, name, example, valid, error }) => {
          const invalid = !!values[key] && !valid(values[key]);
          const fieldId = `${id}-${key}`;
          return (
            <div key={key}>
              <label htmlFor={fieldId}>{name}</label>
              <Input
                id={fieldId}
                required
                autoComplete="off"
                autoCapitalize="none"
                spellCheck={false}
                placeholder={example}
                status={invalid ? "error" : undefined}
                aria-invalid={invalid}
                aria-describedby={invalid ? `${fieldId}-error` : undefined}
                value={values[key]}
                onChange={(event) => onChange({ ...values, [key]: event.target.value })}
              />
              {invalid && (
                <Typography.Text id={`${fieldId}-error`} type="danger">
                  {error}
                </Typography.Text>
              )}
            </div>
          );
        })}
      </div>
      {tooLong && (
        <Typography.Text type="danger" role="alert">
          Shorten the label to keep the version within 64 characters.
        </Typography.Text>
      )}
      {version && filenames && (
        <>
          <Flex align="center" wrap gap="small">
            <code aria-live="polite">{version}</code>
            <Button size="small" icon={<CopyOutlined aria-hidden="true" />} onClick={() => copy(version, "Version")}>
              Copy version
            </Button>
          </Flex>
          <details>
            <summary>Expected filenames</summary>
            <Typography.Text type="secondary">
              Example for Linux AMD64. The manifest is optional. Include one ZIP per platform and keep signed filenames
              unchanged.
            </Typography.Text>
            <pre>{filenames}</pre>
            <Button
              size="small"
              icon={<CopyOutlined aria-hidden="true" />}
              onClick={() => copy(filenames, "Filenames")}
            >
              Copy filenames
            </Button>
          </details>
        </>
      )}
    </Flex>
  );
}
