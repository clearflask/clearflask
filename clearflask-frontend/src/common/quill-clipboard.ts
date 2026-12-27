// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import Quill from 'quill';

const Clipboard = Quill.import('modules/clipboard');

/**
 * Quill collapses whitespace unless the computed style preserves it. The editor shows and saves tabs and repeated spaces
 * as they are, so opening saved content must not lose them.
 *
 * Does not apply to pasted content, which is converted without passing HTML. Outside of code blocks the editor never
 * produces new lines, content with them was written elsewhere and there they are not meant to be visible.
 */
export default class QuillClipboardExtended extends Clipboard {
  convert(html?: string) {
    if (typeof html !== 'string' || /[\r\n]/.test(html.replace(/<pre[^>]*>[^]*?<\/pre>/gi, ''))) {
      return super.convert(html);
    }
    const style = (this as any).container.style;
    style.whiteSpace = 'pre-wrap';
    try {
      return super.convert(html);
    } finally {
      style.whiteSpace = '';
    }
  }
}
