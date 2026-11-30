import { DownloadOutlined, PlusOutlined } from '@ant-design/icons';
import {
  Alert,
  Button,
  Card,
  Col,
  DatePicker,
  Descriptions,
  Form,
  List,
  Modal,
  Row,
  Select,
  Space,
  Statistic,
  Table,
  Tag,
  Typography,
} from 'antd';
import dayjs, { type Dayjs } from 'dayjs';
import { useState } from 'react';
import { Link, useSearchParams } from 'react-router-dom';
import { api, download, newIdempotencyKey, type Page } from '../../api/client';
import type { PeriodMetrics, ReportListItem, ReportScopes, ReportView } from '../../api/types';
import { AsyncView, EmptyState, errorText } from '../../components/StateViews';
import { formatDateTime, formatPercent, statusColor } from '../../components/format';
import { useApi } from '../../hooks/useApi';
import ReportCharts from './ReportCharts';

const IN_PROGRESS = new Set(['QUEUED', 'GENERATING', 'VALIDATING']);

/** KPI cards; values are the snapshot's own numbers. Growth is only shown where the snapshot provides it. */
export function KpiCards({
  current,
  previous,
  growth,
}: {
  current: PeriodMetrics;
  previous: PeriodMetrics;
  growth?: number | null;
}) {
  const items: { title: string; value: number | string; previous?: number }[] = [
    { title: 'Headcount', value: current.headcount, previous: previous.headcount },
    ...(growth !== undefined ? [{ title: 'Headcount growth', value: formatPercent(growth) }] : []),
    { title: 'New joiners', value: current.newJoiners, previous: previous.newJoiners },
    { title: 'Departures', value: current.departures, previous: previous.departures },
    { title: 'Net change', value: current.netChange, previous: previous.netChange },
    { title: 'Leave usage (days)', value: current.leaveUsageDays, previous: previous.leaveUsageDays },
  ];
  return (
    <Row gutter={[16, 16]} data-testid="kpi-cards">
      {items.map((i) => (
        <Col key={i.title} xs={12} md={8} xl={4}>
          <Card size="small">
            <Statistic title={i.title} value={i.value} />
            {i.previous !== undefined && <Typography.Text type="secondary">Previous: {i.previous}</Typography.Text>}
          </Card>
        </Col>
      ))}
    </Row>
  );
}

function GenerateDialog({ scopes, onClose, onCreated }: { scopes: ReportScopes; onClose: () => void; onCreated: () => void }) {
  const [month, setMonth] = useState<Dayjs>(dayjs().subtract(1, 'month'));
  const [scope, setScope] = useState<string>(scopes.tenant ? 'TENANT' : (scopes.departments[0]?.id ?? ''));
  const [key] = useState(newIdempotencyKey);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [jobId, setJobId] = useState<string | null>(null);

  const submit = async () => {
    setBusy(true);
    setError(null);
    try {
      const res = await api<{ reportId: string; jobId: string }>('/api/v1/reports', {
        method: 'POST',
        idempotencyKey: key,
        body: {
          template: 'HR_MONTHLY',
          period: month.format('YYYY-MM'),
          ...(scope !== 'TENANT' ? { departmentId: scope } : {}),
        },
      });
      setJobId(res.jobId);
      onCreated();
    } catch (e) {
      setError(errorText(e));
    } finally {
      setBusy(false);
    }
  };

  return (
    <Modal
      title="Generate monthly HR report"
      open
      onCancel={onClose}
      onOk={() => (jobId ? onClose() : void submit())}
      okText={jobId ? 'Close' : 'Generate'}
      confirmLoading={busy}
    >
      {error && <Alert type="error" role="alert" title={error} style={{ marginBottom: 12 }} />}
      {jobId ? (
        <Alert
          type="success"
          title="Report generation started."
          description={<Link to={`/agent-jobs?job=${jobId}`}>Follow the agent task live</Link>}
        />
      ) : (
        <Form layout="vertical">
          <Form.Item label="Month (completed months only)">
            <DatePicker
              picker="month"
              value={month}
              onChange={(v) => v && setMonth(v)}
              disabledDate={(d) => !d.isBefore(dayjs().startOf('month'))}
            />
          </Form.Item>
          <Form.Item label="Scope">
            <Select
              value={scope}
              onChange={setScope}
              options={[
                ...(scopes.tenant ? [{ value: 'TENANT', label: 'Whole tenant' }] : []),
                ...scopes.departments.map((d) => ({ value: d.id, label: `${d.code} · ${d.name}` })),
              ]}
            />
          </Form.Item>
        </Form>
      )}
    </Modal>
  );
}

function ReportDetail({ reportId }: { reportId: string }) {
  const [poll, setPoll] = useState(false);
  const report = useApi<ReportView>(`/api/v1/reports/${reportId}`, poll ? 5000 : undefined);
  const [department, setDepartment] = useState<string | null>(null);
  const [downloadError, setDownloadError] = useState<string | null>(null);
  const inProgress = report.data ? IN_PROGRESS.has(report.data.status) : false;
  if (inProgress !== poll) setPoll(inProgress);

  return (
    <AsyncView state={report}>
      {(r) => {
        const dept = r.metrics?.departmentBreakdown.find((d) => d.departmentId === department) ?? null;
        return (
          <Space orientation="vertical" size="middle" style={{ width: '100%' }}>
            <Card
              title={
                <Space>
                  {`HR report ${r.period}`}
                  <Tag color={statusColor(r.status)}>{r.status}</Tag>
                  {r.scope.name && <Tag>{r.scope.name}</Tag>}
                </Space>
              }
              extra={
                <Space>
                  {r.metrics && r.metrics.departmentBreakdown.length > 1 && (
                    <Select
                      aria-label="Department filter"
                      style={{ width: 200 }}
                      value={department ?? 'ALL'}
                      onChange={(v) => setDepartment(v === 'ALL' ? null : v)}
                      options={[
                        { value: 'ALL', label: 'All departments' },
                        ...r.metrics.departmentBreakdown.map((d) => ({ value: d.departmentId, label: d.departmentName })),
                      ]}
                    />
                  )}
                  <Button
                    icon={<DownloadOutlined />}
                    disabled={!r.pdfAvailable}
                    onClick={() =>
                      void download(`/api/v1/reports/${r.reportId}/download`, `hr-report-${r.period}.pdf`).catch(
                        (e: unknown) => setDownloadError(errorText(e)),
                      )
                    }
                  >
                    PDF
                  </Button>
                </Space>
              }
            >
              {downloadError && <Alert type="error" title={downloadError} style={{ marginBottom: 12 }} />}
              {r.failureReason && <Alert type="error" title={`Generation failed: ${r.failureReason}`} />}
              {inProgress && <Alert type="info" showIcon title="The report is being generated…" />}
              {r.metrics ? (
                <KpiCards
                  current={dept ? dept.current : r.metrics.current}
                  previous={dept ? dept.previous : r.metrics.previous}
                  growth={dept ? undefined : r.metrics.headcountGrowth}
                />
              ) : (
                !inProgress && <EmptyState description="No metric snapshot for this report" />
              )}
            </Card>
            {r.metrics && r.metrics.departmentBreakdown.length > 0 && (
              <Card>
                <ReportCharts metrics={r.metrics} departmentId={department} />
              </Card>
            )}
            {r.rendered && (
              <Card title="Summary">
                <Typography.Title level={5}>{r.rendered.headline}</Typography.Title>
                <List size="small" header="Key findings" dataSource={r.rendered.keyFindings} renderItem={(f) => <List.Item>{f}</List.Item>} />
                {r.rendered.risks.length > 0 && (
                  <List size="small" header="Risks" dataSource={r.rendered.risks} renderItem={(f) => <List.Item>{f}</List.Item>} />
                )}
              </Card>
            )}
            <Card size="small" title="Provenance">
              <Descriptions size="small" column={1}>
                <Descriptions.Item label="Snapshot checksum">
                  <Typography.Text code>{r.metricSnapshotChecksum ?? '—'}</Typography.Text>
                </Descriptions.Item>
                <Descriptions.Item label="Version">{r.versionNumber ?? '—'}</Descriptions.Item>
                <Descriptions.Item label="Approval">
                  {r.approval ? `${r.approval.status}${r.approval.approverDisplayName ? ` · ${r.approval.approverDisplayName}` : ''}` : '—'}
                </Descriptions.Item>
                <Descriptions.Item label="Published">{formatDateTime(r.publishedAt)}</Descriptions.Item>
              </Descriptions>
            </Card>
          </Space>
        );
      }}
    </AsyncView>
  );
}

export default function ReportsPage() {
  const [params, setParams] = useSearchParams();
  const [period, setPeriod] = useState<Dayjs | null>(null);
  const query = period ? `period=${period.format('YYYY-MM')}&` : '';
  const list = useApi<Page<ReportListItem>>(`/api/v1/reports?${query}size=50`);
  const scopes = useApi<ReportScopes>('/api/v1/reports/scopes');
  const [generating, setGenerating] = useState(false);
  const selected = params.get('report') ?? list.data?.items[0]?.id ?? null;
  const canGenerate = scopes.data && (scopes.data.tenant || scopes.data.departments.length > 0);

  return (
    <Row gutter={16}>
      <Col xs={24} xl={8}>
        <Card
          title="Reports"
          extra={
            <Space>
              <DatePicker picker="month" aria-label="Month" value={period} onChange={setPeriod} allowClear />
              {canGenerate && (
                <Button type="primary" icon={<PlusOutlined />} onClick={() => setGenerating(true)}>
                  Generate
                </Button>
              )}
            </Space>
          }
        >
          <AsyncView state={list} isEmpty={(p) => p.items.length === 0} emptyText="No reports you can see">
            {(p) => (
              <Table<ReportListItem>
                size="small"
                rowKey="id"
                dataSource={p.items}
                pagination={false}
                onRow={(r) => ({ onClick: () => setParams({ report: r.id }), style: { cursor: 'pointer' } })}
                rowClassName={(r) => (r.id === selected ? 'ant-table-row-selected' : '')}
                columns={[
                  { title: 'Period', dataIndex: 'period' },
                  { title: 'Scope', dataIndex: 'scopeType' },
                  { title: 'Status', dataIndex: 'status', render: (s: string) => <Tag color={statusColor(s)}>{s}</Tag> },
                ]}
              />
            )}
          </AsyncView>
        </Card>
      </Col>
      <Col xs={24} xl={16}>
        {selected ? <ReportDetail key={selected} reportId={selected} /> : <EmptyState description="Select a report" />}
      </Col>
      {generating && scopes.data && (
        <GenerateDialog scopes={scopes.data} onClose={() => setGenerating(false)} onCreated={() => list.reload()} />
      )}
    </Row>
  );
}
