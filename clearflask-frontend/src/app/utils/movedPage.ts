// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0

/**
 * Pages that emails already sent still link to. The query is kept as it may hold a login token when rendering
 * server-side.
 */
export const getMovedPageUrl = (location: { pathname: string, search?: string }): string | undefined => {
  const match = /^(\/embed)?\/transaction\/?$/.exec(location.pathname);
  return match ? `${match[1] || ''}/account${location.search || ''}` : undefined;
};
