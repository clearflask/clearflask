// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
const escapeHtml = (text: string): string => text
  .replace(/&/g, '&amp;')
  .replace(/</g, '&lt;')
  .replace(/>/g, '&gt;')
  .replace(/"/g, '&quot;')
  .replace(/'/g, '&#39;');

export const textToHtml = (text: string): string =>
  `<div>${text}</div>`;

export const quillBold = (html: string): string =>
  `<strong>${html}</strong>`;

export const quillBlockQuote = (html: string): string =>
  `<blockquote>${html}</blockquote>`;

export const quillQuote = (html: string, author: string, genMsg: (author: string) => string): string =>
  textToHtml(genMsg(quillBold(escapeHtml(author)))) + quillBlockQuote(html);
