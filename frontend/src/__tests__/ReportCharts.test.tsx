import { render, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import type { ReportMetrics } from '../api/types';
import ReportCharts, { buildChartOptions } from '../pages/reports/ReportCharts';
import { KpiCards } from '../pages/reports/ReportsPage';

// TEST-ONLY stub: echarts needs a canvas; capture the option the page would draw instead.
const drawn: Record<string, unknown>[] = [];
vi.mock('echarts-for-react', () => ({
  default: ({ option }: { option: Record<string, unknown> }) => {
    drawn.push(option);
    return <div data-testid="chart-stub" />;
  },
}));

/** Shape of an immutable metric snapshot as returned by GET /api/v1/reports/{id} (stub model, fixed numbers). */
const snapshot: ReportMetrics = {
  current: { headcount: 42, newJoiners: 3, departures: 1, netChange: 2, leaveUsageDays: 37.5 },
  previous: { headcount: 40, newJoiners: 2, departures: 2, netChange: 0, leaveUsageDays: 30 },
  headcountGrowth: 0.05,
  departmentBreakdown: [
    {
      departmentId: 'it',
      departmentCode: 'IT',
      departmentName: 'Information Technology',
      current: { headcount: 20, newJoiners: 2, departures: 0, netChange: 2, leaveUsageDays: 15 },
      previous: { headcount: 18, newJoiners: 1, departures: 1, netChange: 0, leaveUsageDays: 12 },
    },
    {
      departmentId: 'hr',
      departmentCode: 'HR',
      departmentName: 'Human Resources',
      current: { headcount: 22, newJoiners: 1, departures: 1, netChange: 0, leaveUsageDays: 22.5 },
      previous: { headcount: 22, newJoiners: 1, departures: 1, netChange: 0, leaveUsageDays: 18 },
    },
  ],
};

type Bar = { xAxis: { data: string[] }; series: { name: string; data: number[] }[] };

describe('Report charts', () => {
  it('charts the snapshot numbers unchanged, per department', () => {
    const o = buildChartOptions(snapshot, null) as unknown as Record<'headcount' | 'movement' | 'leave', Bar>;
    expect(o.headcount.xAxis.data).toEqual(['Information Technology', 'Human Resources']);
    expect(o.headcount.series.map((s) => [s.name, s.data])).toEqual([
      ['Previous', [18, 22]],
      ['Current', [20, 22]],
    ]);
    expect(o.movement.series.map((s) => s.data)).toEqual([
      [2, 1],
      [0, 1],
    ]);
    expect(o.leave.series[1]!.data).toEqual([15, 22.5]);
    // charts agree with the tenant KPIs: department rows sum to the snapshot totals
    const sum = (xs: number[]) => xs.reduce((a, b) => a + b, 0);
    expect(sum(o.headcount.series[1]!.data)).toBe(snapshot.current.headcount);
    expect(sum(o.leave.series[1]!.data)).toBe(snapshot.current.leaveUsageDays);
  });

  it('filters to one department', () => {
    const o = buildChartOptions(snapshot, 'hr') as unknown as Record<'headcount' | 'movement' | 'leave', Bar>;
    expect(o.headcount.xAxis.data).toEqual(['Human Resources']);
    expect(o.headcount.series[1]!.data).toEqual([22]);
  });

  it('renders three charts from the same options', () => {
    drawn.length = 0;
    render(<ReportCharts metrics={snapshot} departmentId={null} />);
    expect(screen.getAllByTestId('chart-stub')).toHaveLength(3);
    expect(drawn).toEqual(Object.values(buildChartOptions(snapshot, null)));
  });

  it('KPI cards show the snapshot values and growth', () => {
    render(<KpiCards current={snapshot.current} previous={snapshot.previous} growth={snapshot.headcountGrowth} />);
    const cards = screen.getByTestId('kpi-cards');
    expect(cards).toHaveTextContent('Headcount42');
    expect(cards).toHaveTextContent('Previous: 40');
    expect(cards).toHaveTextContent('Leave usage (days)37.5');
    expect(cards).toHaveTextContent('Headcount growth5');
  });

  it('KPI cards omit growth when the snapshot has none for the scope', () => {
    render(<KpiCards current={snapshot.current} previous={snapshot.previous} />);
    expect(screen.getByTestId('kpi-cards')).not.toHaveTextContent('Headcount growth');
  });
});
