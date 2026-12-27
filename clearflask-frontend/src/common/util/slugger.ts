// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
export default function stringToSlug(val?: string): string {
  return val
    ? val.toLowerCase().replace(/[^0-9a-z]+/g, '-')
    : '';
}

/** Never empty nor one of the other slugs, unlike above */
export function stringToUniqueSlug(val: string | undefined, fallback: string, otherSlugs: Set<string>): string {
  const slug = stringToSlug(val);
  const base = /[0-9a-z]/.test(slug) ? slug : fallback;
  var unique = base;
  for (let i = 2; otherSlugs.has(unique); i++) unique = `${base}-${i}`;
  return unique;
}
