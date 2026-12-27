// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0

/** Match statuses by name, ignoring case and allowing for partial match */
export const suggestJiraStatusMap = (
  cfStatuses: Array<{ statusId: string; name: string }>,
  jiraStatuses: Array<{ name: string }>,
): { [cfStatusId: string]: string } => {
  const statusMap: { [cfStatusId: string]: string } = {};
  cfStatuses.forEach(cfStatus => {
    const cfNameLower = cfStatus.name.toLowerCase();
    const matchingJiraStatus = jiraStatuses.find(jStatus =>
      jStatus.name && (
        jStatus.name.toLowerCase().includes(cfNameLower) ||
        cfNameLower.includes(jStatus.name.toLowerCase())
      )
    );
    if (matchingJiraStatus) {
      statusMap[cfStatus.statusId] = matchingJiraStatus.name;
    }
  });
  return statusMap;
}
