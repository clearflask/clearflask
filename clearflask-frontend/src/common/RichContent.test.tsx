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
  const enqueueSnackbar = jest.fn();
  let uploadImage: jest.Mock;
  let onUploadingChange: jest.Mock;
  const Harness = (props: { initial: string }) => {
    const [value, setValue] = React.useState(props.initial);
    return (
      <RichEditorInternal
        {...{} as any}
        multiline
        iAgreeInputIsSanitized
        uploadImage={uploadImage}
        onUploadingChange={onUploadingChange}
        projectId='project'
        enqueueSnackbar={enqueueSnackbar}
        value={value}
        onChange={(e: any) => { onChange(e.target.value); setValue(e.target.value); }}
        inputRef={(ref: any) => { if (ref) editor = ref.editorRef.current.getEditor(); }}
      />
    );
  };
  beforeEach(() => {
    assigned.length = 0;
    onChange = jest.fn();
    uploadImage = jest.fn();
    onUploadingChange = jest.fn();
    enqueueSnackbar.mockClear();
    (window as any).fetch = jest.fn().mockRejectedValue('blocked');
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

  const flush = () => act(async () => { for (let i = 0; i < 20; i++) await Promise.resolve(); });
  const deferUploads = () => {
    const uploads: Array<{ resolve: (url: string) => void, reject: (error: any) => void }> = [];
    uploadImage.mockImplementation(() => new Promise((resolve, reject) => uploads.push({ resolve, reject })));
    return uploads;
  };
  const images = () => editor.getContents().ops.map((op: any) => op.insert.image).filter((image: any) => !!image);
  const insert = (index: number, ...contents: any[]) => act(() => {
    editor.updateContents({ ops: [...(index ? [{ retain: index }] : []), ...contents.map(content => ({ insert: content }))] }, 'user');
  });
  const OWN_IMAGE = 'https://clearflask-upload.s3.amazonaws.com/img/ugc/project/user/file.png?X-Amz-Signature=a';
  const PNG_PREFIX = 'data:image/png;base64,' + 'A'.repeat(60);

  test('reports uploads in progress', async () => {
    const uploads = deferUploads();
    render('<div>text</div>');
    insert(0, { image: PNG_PREFIX + 'AAAA' });
    insert(3, { image: PNG_PREFIX + 'BBBB' });
    expect(onUploadingChange.mock.calls).toEqual([[true]]);
    uploads[0].resolve('https://example.com/a.png');
    await flush();
    expect(onUploadingChange.mock.calls).toEqual([[true]]);
    uploads[1].reject('failed');
    await flush();
    expect(onUploadingChange.mock.calls).toEqual([[true], [false]]);
    expect(images()).toEqual(['https://example.com/a.png']);
  });
  test('an editor closed while uploading does not hold up its form', () => {
    deferUploads();
    render('<div>text</div>');
    insert(0, { image: PNG_PREFIX + 'AAAA' });
    act(() => { ReactDOM.unmountComponentAtNode(container); });
    expect(onUploadingChange.mock.calls).toEqual([[true], [false]]);
  });
  test('images pasted together keep their order', async () => {
    const uploads = deferUploads();
    render('<div>text</div>');
    insert(2, 'pasted', { image: PNG_PREFIX + 'AAAA' }, ' and ', { image: PNG_PREFIX + 'BBBB' });
    uploads[1].resolve('https://example.com/b.png');
    await flush();
    uploads[0].resolve('https://example.com/a.png');
    await flush();
    expect(images()).toEqual(['https://example.com/a.png', 'https://example.com/b.png']);
  });
  test('an uploaded image is kept when it is inserted again', async () => {
    render(`<div>before</div><div><img src="${OWN_IMAGE}"></div>`);
    act(() => { editor.history.cutoff(); editor.deleteText(7, 1, 'user'); });
    expect(images()).toEqual([]);
    act(() => { editor.history.undo(); });
    await flush();
    expect(window.fetch).not.toHaveBeenCalled();
    expect(images()).toEqual([OWN_IMAGE]);
  });
  test('an external image that cannot be fetched is removed, unless it was restored by undo', async () => {
    render('<div>before</div><div><img src="https://example.com/a.png"></div>');
    act(() => { editor.history.cutoff(); editor.deleteText(7, 1, 'user'); });
    act(() => { editor.history.undo(); });
    await flush();
    expect(images()).toEqual(['https://example.com/a.png']);
    insert(0, { image: 'https://example.com/b.png' });
    await flush();
    expect(images()).toEqual(['https://example.com/a.png']);
    expect(enqueueSnackbar).toHaveBeenCalled();
  });
  test('backspace in another field does not delete the selected image', async () => {
    render(`<div>before</div><div><img src="${OWN_IMAGE}"></div>`);
    const other = document.createElement('input');
    document.body.appendChild(other);
    const selectImage = () => editor.getModule('imageResize').show(container.querySelector('.ql-editor img'));
    const backspace = (target: Element) => act(() => {
      target.dispatchEvent(Object.assign(new Event('keyup', { bubbles: true }), { keyCode: 8 }));
    });
    selectImage();
    act(() => { other.dispatchEvent(new MouseEvent('mousedown', { bubbles: true })); });
    backspace(other);
    await flush();
    expect(images()).toEqual([OWN_IMAGE]);

    selectImage();
    backspace(document.body);
    await flush();
    expect(images()).toEqual([]);
    other.remove();
  });
  test('opening saved content keeps tabs and repeated spaces', () => {
    // Missing in jsdom
    const getComputedStyle = window.getComputedStyle;
    const spy = jest.spyOn(window, 'getComputedStyle').mockImplementation((element: Element) => {
      const style = getComputedStyle(element);
      let ancestor: Element | null = element;
      while (ancestor && !(ancestor as HTMLElement).style.whiteSpace) ancestor = ancestor.parentElement;
      return new Proxy(style, { get: (target, name) => name === 'whiteSpace' ? (ancestor as HTMLElement | null)?.style.whiteSpace || 'normal' : target[name] });
    });
    try {
      render('<div>a\t\tb   c</div>');
      expect(editor.getText()).toBe('a\t\tb   c\n');
      render('<div>a\n  b</div>');
      expect(editor.getText()).toBe('a b\n');
    } finally {
      spy.mockRestore();
    }
  });
});
