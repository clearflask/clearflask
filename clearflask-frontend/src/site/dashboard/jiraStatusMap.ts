// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import * as Admin from '../../api/admin';

export const getJiraCategoryStatuses = (config: Admin.ConfigAdmin): Admin.IdeaStatus[] =>
  config.content.categories.find(c => c.categoryId === config.jira?.createWithCategoryId)?.workflow?.statuses || [];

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

/**
 * Leave out statuses that are not in the linked category and suggest mappings if none are left.
 * Returns the same object if there is nothing to change.
 */
export const refreshJiraStatusSync = (
  statusSync: Admin.JiraStatusSync,
  cfStatuses: Array<{ statusId: string; name: string }>,
  jiraStatuses?: Array<{ name: string }>,
): Admin.JiraStatusSync => {
  if (!cfStatuses.length) return statusSync;
  const statusIds = new Set(cfStatuses.map(cfStatus => cfStatus.statusId));
  const previousEntries = Object.entries(statusSync.statusMap || {});
  const entries = previousEntries.filter(([cfStatusId]) => statusIds.has(cfStatusId));
  const statusMap: { [cfStatusId: string]: string } = entries.length
    ? entries.reduce((map, [cfStatusId, name]) => ({ ...map, [cfStatusId]: name }), {})
    : suggestJiraStatusMap(cfStatuses, jiraStatuses || []);
  const isDefaultKept = statusSync.defaultCfStatusId === undefined || statusIds.has(statusSync.defaultCfStatusId);
  if (isDefaultKept && entries.length === previousEntries.length && Object.keys(statusMap).length === entries.length) return statusSync;
  return {
    ...statusSync,
    statusMap,
    defaultCfStatusId: isDefaultKept ? statusSync.defaultCfStatusId : undefined,
  };
}
