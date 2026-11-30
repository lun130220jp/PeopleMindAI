import ReactECharts from 'echarts-for-react';
import { Col, Row } from 'antd';
import type { DepartmentMetrics, ReportMetrics } from '../../api/types';

export interface ChartOptions {
  headcount: Record<string, unknown>;
  movement: Record<string, unknown>;
  leave: Record<string, unknown>;
}

/**
 * Pure mapping from the immutable metric snapshot to chart options. Every number shown comes straight from the
 * snapshot (no recomputation in the browser), so the charts always agree with the KPI cards and the PDF.
 */
export function buildChartOptions(metrics: ReportMetrics, departmentId: string | null): ChartOptions {
  const rows: DepartmentMetrics[] = departmentId
    ? metrics.departmentBreakdown.filter((d) => d.departmentId === departmentId)
    : metrics.departmentBreakdown;
  const names = rows.map((d) => d.departmentName);
  const bar = (title: string, series: { name: string; data: number[] }[]) => ({
    title: { text: title, textStyle: { fontSize: 14 } },
    tooltip: { trigger: 'axis' },
    legend: { bottom: 0 },
    grid: { left: 40, right: 16, top: 40, bottom: 48 },
    xAxis: { type: 'category', data: names },
    yAxis: { type: 'value', minInterval: 1 },
    series: series.map((s) => ({ ...s, type: 'bar' })),
  });
  return {
    headcount: bar('Headcount by department', [
      { name: 'Previous', data: rows.map((d) => d.previous.headcount) },
      { name: 'Current', data: rows.map((d) => d.current.headcount) },
    ]),
    movement: bar('Joiners and departures', [
      { name: 'New joiners', data: rows.map((d) => d.current.newJoiners) },
      { name: 'Departures', data: rows.map((d) => d.current.departures) },
    ]),
    leave: bar('Leave usage (days)', [
      { name: 'Previous', data: rows.map((d) => d.previous.leaveUsageDays) },
      { name: 'Current', data: rows.map((d) => d.current.leaveUsageDays) },
    ]),
  };
}

export default function ReportCharts({ metrics, departmentId }: { metrics: ReportMetrics; departmentId: string | null }) {
  const o = buildChartOptions(metrics, departmentId);
  return (
    <Row gutter={16} data-testid="report-charts">
      {(['headcount', 'movement', 'leave'] as const).map((k) => (
        <Col key={k} xs={24} lg={8}>
          <ReactECharts option={o[k]} style={{ height: 280 }} notMerge />
        </Col>
      ))}
    </Row>
  );
}
