import { Alert, Button, Modal, Popconfirm, Space, Table, Typography, message } from "antd";
import { useEffect, useRef, useState } from "react";
import axiosInstance from "@/config/axiosConfig";
import { apiUrl } from "@/config/apiUrls";

type Runner = { id: string; state: string; lastSeen: number; job?: number; phase?: string; assignment?: string };
export function PullRunners({ id }: { id: string }) {
  const base = apiUrl(`/agents/v1/${id}`);
  const [open, setOpen] = useState(false);
  const [runners, setRunners] = useState<Runner[]>([]);
  const [error, setError] = useState(false);
  const generation = useRef(0);
  const [secret, setSecret] = useState("");
  useEffect(() => {
    if (!open) return;
    let current = true;
    const load = async () => {
      try {
        const { data } = await axiosInstance.get<Runner[]>(`${base}/runners`);
        if (current) {
          setRunners(data);
          setError(false);
        }
      } catch {
        if (current) setError(true);
      }
    };
    void load();
    const timer = setInterval(load, 5000);
    return () => {
      current = false;
      clearInterval(timer);
    };
  }, [open, base]);
  const manage = async (path: string) => {
    const enrollment = path.startsWith("enrollment/");
    const request = enrollment ? ++generation.current : generation.current;
    try {
      const { data } = await axiosInstance.post(`${base}/${path}`);
      if (request !== generation.current) return;
      if (enrollment) setSecret(data?.token ?? "");
      message.success("Agent updated");
    } catch {
      message.error("Could not update this agent. Check your permissions.");
    }
  };
  return (
    <>
      <Button onClick={() => setOpen(true)}>Manage runners</Button>
      <Modal
        title="Pull runners"
        width={840}
        open={open}
        footer={null}
        onCancel={() => {
          generation.current++;
          setOpen(false);
          setSecret("");
        }}
      >
        <Space direction="vertical" style={{ width: "100%" }}>
          <Typography.Text>
            Store the enrollment token in a Kubernetes Secret in the executor namespace. Each Pod registers
            independently.
          </Typography.Text>
          <Space>
            <Popconfirm
              title="Issue a token and invalidate any previous enrollment token?"
              onConfirm={() => manage("enrollment/rotate")}
            >
              <Button type="primary">Generate enrollment token</Button>
            </Popconfirm>
            <Popconfirm
              title="Block new enrollments? Existing runners will remain active."
              onConfirm={() => manage("enrollment/revoke")}
            >
              <Button danger>Revoke enrollment</Button>
            </Popconfirm>
          </Space>
          {secret && (
            <Alert
              type="warning"
              message="Copy now. You cannot retrieve this credential later."
              description={<Typography.Text copyable>{secret}</Typography.Text>}
            />
          )}
          <pre>
            {
              "executor:\n  dispatchMode: PULL\n  zeroSecret:\n    enabled: true\n  pull:\n    registration:\n      existingSecret: production-agent-enrollment\n      key: token"
            }
          </pre>
          {error && <Alert type="error" message="Unable to refresh runner status" />}
          <Table
            rowKey="id"
            size="small"
            dataSource={runners}
            columns={[
              {
                title: "Runner",
                dataIndex: "id",
                render: (value: string) => (
                  <Typography.Text copyable={{ text: value }}>{value.slice(0, 8)}</Typography.Text>
                ),
              },
              {
                title: "Status",
                render: (_, r) =>
                  r.phase ?? (r.state === "ACTIVE" && Date.now() - r.lastSeen > 65000 ? "OFFLINE" : r.state),
              },
              { title: "Job", dataIndex: "job" },
              { title: "Last seen", render: (_, r) => new Date(r.lastSeen).toLocaleTimeString() },
              {
                title: "Actions",
                render: (_, r) => (
                  <Space>
                    {r.phase === "ORPHANED" && (
                      <Popconfirm
                        title="Confirm the old worker has stopped, the job is terminal and state has been checked before releasing this workspace."
                        onConfirm={() => manage(`assignments/${r.assignment}/resolve`)}
                      >
                        <Button size="small" danger>
                          Release hold
                        </Button>
                      </Popconfirm>
                    )}
                    <Button
                      size="small"
                      disabled={r.state !== "ACTIVE"}
                      onClick={() => manage(`runners/${r.id}/drain`)}
                    >
                      Drain
                    </Button>
                    <Popconfirm
                      title="Revoke this runner? Active work will require reconciliation."
                      onConfirm={() => manage(`runners/${r.id}/revoke`)}
                    >
                      <Button danger size="small" disabled={r.state === "REVOKED"}>
                        Revoke
                      </Button>
                    </Popconfirm>
                  </Space>
                ),
              },
            ]}
          />
        </Space>
      </Modal>
    </>
  );
}
