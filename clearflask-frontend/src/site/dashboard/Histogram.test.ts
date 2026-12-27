// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import { fillHistogramDays } from './Histogram';
jest.mock('../../Main', () => ({}));
jest.mock('../../api/server', () => ({}));
jest.mock('./DashboardHomeBox', () => () => null);

const timezone = process.env.TZ;
afterEach(() => { if (timezone === undefined) delete process.env.TZ; else process.env.TZ = timezone; });

test.each(['America/Los_Angeles', 'UTC', 'Asia/Tokyo'])('days are matched in %s', tz => {
  process.env.TZ = tz;
  const point = (day: string, cnt: number) => ({ ts: new Date(day), cnt });
  const days = fillHistogramDays([
    point('2026-12-13', 9), point('2026-12-14', 1), point('2026-12-17', 2), point('2026-12-21', 3),
  ], { min: new Date('2026-12-14T18:00:00.000Z'), max: new Date('2026-12-21T18:00:00.005Z') });
  expect(days.map(day => day.y)).toEqual([1, 0, 0, 2, 0, 0, 0, 3]);
  expect(days[0].x).toBe(Date.parse('2026-12-14T18:00:00.000Z'));
});
test('today is included when the range is short of an hour', () => {
  const days = fillHistogramDays([{ ts: new Date('2026-03-10'), cnt: 4 }],
    { min: new Date('2026-03-03T18:00:00Z'), max: new Date('2026-03-10T17:00:00Z') });
  expect(days.map(day => day.y)).toEqual([0, 0, 0, 0, 0, 0, 0, 4]);
});
test('range defaults to the points', () => {
  expect(fillHistogramDays([])).toEqual([]);
  expect(fillHistogramDays([{ ts: new Date('2026-12-14'), cnt: 1 }, { ts: new Date('2026-12-16'), cnt: 2 }]).map(day => day.y)).toEqual([1, 0, 2]);
});
