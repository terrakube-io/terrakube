import { CloudServerOutlined, ExportOutlined } from "@ant-design/icons";
import { Tag } from "antd";
import { Link, useParams } from "react-router-dom";
import { parseProviderDescription } from "../Modules/registryHelpers";
import { FlatProvider } from "./types";
import "../Modules/Module.css";
import "./HostedProvider.css";

type Params = {
  orgid: string;
};

type Props = {
  providers: FlatProvider[];
};

// FR-002: providers whose files were uploaded to Terrakube, as opposed to imported ones.
export const CustomProviderTag = () => (
  <Tag className="registry-custom-tag" title="Uploaded to this organization, not imported from a public registry">
    Custom
  </Tag>
);

export const ProviderList = ({ providers }: Props) => {
  const { orgid } = useParams<Params>();

  return (
    <ul className="registry-cards">
      {providers.map((item) => {
        const { text, source } = parseProviderDescription(item.description);
        return (
          <li key={item.id} className="registry-card">
            <span className="registry-card-icon" aria-hidden="true">
              <CloudServerOutlined />
            </span>
            <div className="registry-card-body">
              <span className="registry-card-title">
                <Link to={`/organizations/${orgid}/registry/providers/${item.id}`} className="registry-card-name">
                  {item.name}
                </Link>
                {item.hosted && <CustomProviderTag />}
              </span>
              {text && <span className="registry-card-description">{text}</span>}
              <span className="registry-card-meta">
                {item.registryNamespace && <span>By {item.registryNamespace}</span>}
                {item.latestVersion && (
                  <span>
                    Version <code>{item.latestVersion}</code>
                  </span>
                )}
                {source && (
                  <a href={source.url} target="_blank" rel="noopener noreferrer">
                    {source.label} <ExportOutlined aria-label="opens in a new tab" />
                  </a>
                )}
              </span>
            </div>
          </li>
        );
      })}
    </ul>
  );
};

export default ProviderList;
