// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import windowIso from '../windowIso';
import { isProd, isSelfHostLike } from './detectEnv';

/**
 * Whether this page is on the parent domain, where the account session lives and where project content also appears:
 * in the dashboard and in the product's own portal pages mounted by Site.tsx.
 *
 * Self-host serves dashboard and portal from one origin by design, so it does not count.
 * Gives the same answer during SSR and in the browser, so it may decide what is hydrated.
 */
export const isSharedAccountOrigin = (): boolean => !isSelfHostLike()
  // Same parent-domain detection as Main.tsx so the dev server on localhost behaves like the dashboard
  && (windowIso.location.hostname === windowIso.parentDomain
    || (!isProd() && windowIso.location.hostname === 'localhost'));
