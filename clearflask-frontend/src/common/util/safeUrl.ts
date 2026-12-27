// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import windowIso from '../windowIso';

const WEB_PROTOCOLS = ['http:', 'https:'];
const LINK_PROTOCOLS = [...WEB_PROTOCOLS, 'mailto:', 'tel:'];

const filterUrl = (url: string | undefined, protocols: string[]): string | undefined => {
  if (!url) return undefined;
  try {
    // Relative URLs are resolved the same way the browser would, so they stay allowed
    return protocols.includes(new URL(url, windowIso.location.href).protocol) ? url : undefined;
  } catch (e) {
    return undefined;
  }
};

/** Project-supplied URL to navigate to or open in a window. Undefined unless it leads to a web page. */
export const safeWebUrl = (url?: string): string | undefined => filterUrl(url, WEB_PROTOCOLS);

/** Project-supplied URL for a link. Undefined unless it leads to a web page, email address or phone number. */
export const safeLinkUrl = (url?: string): string | undefined => filterUrl(url, LINK_PROTOCOLS);

/** Project logo, which may be entered without a scheme. */
export const logoImageUrl = (logoUrl: string): string => (logoUrl.startsWith('https://') || logoUrl.startsWith('http://'))
  ? logoUrl : `https://${logoUrl}`;

/** Project website, which is commonly entered without a scheme. */
export const websiteUrl = (website?: string): string | undefined => {
  const trimmed = website?.trim();
  if (!trimmed) return undefined;
  return trimmed.match(/^https?:\/\//i) ? trimmed : `https://${trimmed}`;
};
