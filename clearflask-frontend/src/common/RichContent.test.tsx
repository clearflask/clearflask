// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import React from 'react';
import ReactDOM from 'react-dom';
import { act } from 'react-dom/test-utils';
import RichEditorInternal from './RichEditorInternal';
import RichViewer from './RichViewer';
import windowIso from './windowIso';
jest.mock('../app/comps/Post', () => ({ MaxContentWidth: 600 }));
jest.mock('notistack', () => ({ withSnackbar: (component: any) => component }));

const MALICIOUS = '<p>hello</p><img src="x" onerror="alert(1)"><svg onload="alert(1)"></svg><a href="javascript:alert(1)">link</a><script>alert(1)</script><style>a{}</style><form action="https://example.com"></form>';
const BENIGN = '<h2>Title</h2><p class="ql-indent-1"><strong>a</strong> <em>b</em> <a href="https://example.com" rel="noreferrer noopener ugc" target="_blank">c</a> <a href="mailto:a@example.com">d</a></p><ul data-checked="true"><li>e</li></ul><pre class="ql-syntax" spellcheck="false">f</pre><img src="https://example.com/a.png" width="100" align="middle">';

let container: HTMLDivElement;
beforeEach(() => { container = document.createElement('div'); document.body.appendChild(container); });
afterEach(() => { act(() => { ReactDOM.unmountComponentAtNode(container); }); container.remove(); windowIso.isSsr = false; });
const expectClean = (html: string) => {
  expect(html).toContain('hello');
  expect(html).not.toMatch(/onerror|onload|javascript:|<script|<style|<form/);
};

test('viewer strips active content', () => {
  act(() => { ReactDOM.render(<RichViewer iAgreeInputIsSanitized html={MALICIOUS} />, container); });
  expectClean(container.innerHTML);
});
test('viewer keeps everything the editor can produce', () => {
  act(() => { ReactDOM.render(<RichViewer iAgreeInputIsSanitized html={BENIGN} />, container); });
  const expected = document.createElement('div');
  expected.innerHTML = BENIGN;
  expect(container.firstElementChild!.childNodes.length).toBe(expected.childNodes.length);
  Array.from(container.firstElementChild!.childNodes).forEach((node, i) => expect(node.isEqualNode(expected.childNodes[i])).toBe(true));
});
test('viewer does not depend on a DOM during SSR', () => {
  windowIso.isSsr = true as any;
  act(() => { ReactDOM.render(<RichViewer iAgreeInputIsSanitized html={BENIGN} />, container); });
  expect(container.querySelector('h2')!.textContent).toBe('Title');
});

describe('editor', () => {
  // Quill parses HTML by assigning it to innerHTML of its detached clipboard container
  const assigned: string[] = [];
  const descriptor = Object.getOwnPropertyDescriptor(Element.prototype, 'innerHTML')!;
  let editor: any;
  let onChange: jest.Mock;
  const Harness = (props: { initial: string }) => {
    const [value, setValue] = React.useState(props.initial);
    return (
      <RichEditorInternal
        {...{} as any}
        multiline
        iAgreeInputIsSanitized
        uploadImage={jest.fn()}
        value={value}
        onChange={(e: any) => { onChange(e.target.value); setValue(e.target.value); }}
        inputRef={(ref: any) => { if (ref) editor = ref.editorRef.current.getEditor(); }}
      />
    );
  };
  beforeEach(() => {
    assigned.length = 0;
    onChange = jest.fn();
    document.execCommand = document.execCommand || (() => false); // Missing in jsdom
    Object.defineProperty(Element.prototype, 'innerHTML', {
      ...descriptor,
      set(html) {
        if (this.ownerDocument === document) assigned.push(html);
        descriptor.set!.call(this, html);
      },
    });
  });
  afterEach(() => { Object.defineProperty(Element.prototype, 'innerHTML', descriptor); });
  const render = (initial: string) => act(() => { ReactDOM.render(<Harness key={initial} initial={initial} />, container); });

  test('never hands active content to Quill', () => {
    render(MALICIOUS);
    const loaded = assigned.filter(html => html.includes('hello'));
    expect(loaded.length).toBeGreaterThan(0);
    loaded.forEach(expectClean);
    expect(container.querySelector('.ql-editor')!.textContent).toContain('hello');
  });
  test('loading content that the editor produced is not an edit', () => {
    render(BENIGN);
    const produced = onChange.mock.calls[0][0];
    act(() => { ReactDOM.unmountComponentAtNode(container); });
    onChange.mockClear();
    render(produced);
    expect(onChange).not.toHaveBeenCalled();
    expect(assigned).toContain(produced);
  });
  test('typing does not reload the editor contents', () => {
    render(BENIGN);
    assigned.length = 0;
    onChange.mockClear();
    act(() => { editor.insertText(0, 'x', 'user'); });
    act(() => { editor.insertText(1, 'y', 'user'); });
    expect(onChange.mock.calls.length).toBe(2);
    expect(onChange.mock.calls[1][0]).toContain('xyTitle');
    expect(assigned.filter(html => html.includes('Title'))).toEqual([]);
  });
});
