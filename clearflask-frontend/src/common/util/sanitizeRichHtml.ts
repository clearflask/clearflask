// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import DOMPurify from 'dompurify';
import windowIso from '../windowIso';

// The rich editor produces links with a target; it never produces stylesheets or forms.
const SANITIZE_OPTIONS = { ADD_ATTR: ['target'], FORBID_TAGS: ['style', 'form'] };

/**
 * Strips anything executable from rich text, whether or not the server sanitized it already.
 *
 * DOMPurify cannot work without a DOM, so during SSR the input is returned as is, and hydration keeps that markup.
 * Content that the server did not sanitize must therefore not be rendered during SSR on a hostname that also serves
 * the dashboard: the parent domain, see isSharedAccountOrigin, and any hostname on self-host.
 */
export const sanitizeRichHtml = (html: string): string => windowIso.isSsr
  ? html
  : DOMPurify.sanitize(html, SANITIZE_OPTIONS);

/** Same, but returns the input verbatim if sanitizing changes only its formatting, such as attribute order. */
export const sanitizeRichHtmlPreserveFormatting = (html: string): string => {
  const sanitized = sanitizeRichHtml(html);
  if (windowIso.isSsr || sanitized === html) return sanitized;
  const inertDocument = windowIso.document.implementation.createHTMLDocument('');
  const parse = (source: string) => {
    const div = inertDocument.createElement('div');
    div.innerHTML = source;
    return div;
  };
  return parse(html).isEqualNode(parse(sanitized)) ? html : sanitized;
};
