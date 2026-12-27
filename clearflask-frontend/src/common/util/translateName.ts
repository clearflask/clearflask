// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0

/**
 * Names of statuses, categories, tags and menus are either a translation key coming from a template, or free text entered
 * by an admin which must be shown as is: it may contain separators and interpolation syntax.
 */
export const translateName = (t: (key: any, options?: any) => any, name: string): string => t(name, {
  ns: 'app',
  nsSeparator: false,
  keySeparator: false,
  skipInterpolation: true,
  defaultValue: name,
});
