// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import { Button } from '@material-ui/core';
import React from 'react';
import windowIso from './windowIso';

const RELOADED_AT_KEY = 'cf-chunk-reloaded-at';
// Longer than it takes a request for a chunk to time out, so that a page that keeps failing is not reloaded forever
const RELOAD_INTERVAL_MS = 10 * 60 * 1000;

/**
 * A page opened before a deploy may ask for a chunk that no longer exists, which only a fresh page can fix. Returns
 * whether the page is about to be reloaded.
 */
export const reloadForNewChunks = (): boolean => {
  if (windowIso.isSsr || windowIso.navigator?.onLine === false) return false;
  try {
    const now = Date.now();
    if (now - Number(windowIso.sessionStorage.getItem(RELOADED_AT_KEY) || 0) < RELOAD_INTERVAL_MS) return false;
    windowIso.sessionStorage.setItem(RELOADED_AT_KEY, String(now));
  } catch (e) {
    return false;
  }
  windowIso.location.reload();
  return true;
};

const LoadFailed = () => (
  <div style={{ margin: 'auto', padding: 24, textAlign: 'center' }}>
    <p>Failed to load this part of the page</p>
    <Button variant="outlined" onClick={() => !windowIso.isSsr && windowIso.location.reload()}>Refresh</Button>
  </div>
);

/** Stands in for a module that failed to load, whichever of its components is asked for. */
export const failedModule: any = new Proxy({}, {
  // Not a promise, as this is what an import resolves to
  get: (_, name) => name === 'then' ? undefined : name === '__esModule' || LoadFailed,
});
