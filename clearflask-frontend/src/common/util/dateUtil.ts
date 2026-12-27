// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0

var timezoneOffsetInMinCached: number | undefined;
export const getTimezoneOffsetInMin = (): number => {
  if (timezoneOffsetInMinCached === undefined) {
    timezoneOffsetInMinCached = (new Date().getTimezoneOffset?.() || 0) * -1;
  }
  return timezoneOffsetInMinCached;
}

/** Minutes to add to a local time to get UTC. Offset is positive ahead of UTC, defaults to the time zone of the browser. */
export const getMinutesToUtc = (offsetInMin?: string): number => {
  const offset = offsetInMin === undefined ? getTimezoneOffsetInMin() : (parseInt(offsetInMin) || 0);
  return 0 - offset;
}
