// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import windowIso from '../windowIso';

/** Repeats a call that was refused for too many cookies, after removing them with the script in index.html. */
export const fetchWithCookieRecovery = (fetchApi: WindowOrWorkerGlobalScope['fetch']): WindowOrWorkerGlobalScope['fetch'] => async (input, init) => {
  const response = await fetchApi(input, init);
  const clearCookies = !windowIso.isSsr && windowIso['cfClearCookies'];
  if (response.status !== 431 || !clearCookies) return response;
  await new Promise(resolve => clearCookies(typeof input === 'string' ? input : (input as Request).url, resolve));
  return fetchApi(input, init);
};
