// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import React from 'react';
import ReactDOM from 'react-dom';
import { act, Simulate } from 'react-dom/test-utils';
import { EditorImpl, NumberProperty, StringProperty } from '../configEditor';
import Property from './Property';

jest.mock('../../../Main', () => ({ importSuccess: i => i, importFailed: () => undefined }));
jest.mock('../../../api/serverAdmin', () => ({ __esModule: true, default: { get: jest.fn() }, DemoUpdateDelay: 300 }));
jest.mock('../../../app/comps/SelectionPicker', () => () => null);
jest.mock('../../../app/utils/Loading', () => () => null);
jest.mock('../../../LanguageKeySelect', () => () => null);
jest.mock('../../../i18n', () => ({ supportedLanguages: [] }));
jest.mock('../../EmojiPicker', () => () => null);
jest.mock('../../MyColorPicker', () => () => null);
jest.mock('../../RichEditor', () => () => null);
jest.mock('../../RichEditorImageUpload', () => () => null);
jest.mock('../../icon/DynamicMuiIcon', () => () => null);
jest.mock('./TableProp', () => () => null);
jest.mock('./UpgradeWrapper', () => ({ children }) => children);
jest.mock('react-i18next', () => ({
  withTranslation: () => Component => props => <Component {...props} i18n={{ exists: () => false }} t={key => key} />,
}));

let container: HTMLDivElement;
let editor: EditorImpl;
const wait = (ms: number) => act(async () => { await new Promise<void>(resolve => setTimeout(resolve, ms)); });
const render = (path: (string | number)[]) => act(() => {
  ReactDOM.render(<Property key="same" server={undefined as any} prop={editor.getProperty(path)} />, container);
});
const input = () => container.querySelector('input')!;
const type = (value: string) => act(() => { Simulate.change(input(), { target: { value } } as any); });

beforeEach(() => {
  editor = new EditorImpl(false);
  container = document.createElement('div');
  document.body.appendChild(container);
});
afterEach(() => {
  act(() => { ReactDOM.unmountComponentAtNode(container); });
  container.remove();
});

test('field follows a change made elsewhere, but not while typing', async () => {
  render(['name']);
  act(() => editor.getProperty<StringProperty>(['name']).set('elsewhere'));
  expect(input().value).toBe('elsewhere');

  type('typed');
  act(() => editor.getProperty<StringProperty>(['name']).set('elsewhere again'));
  expect(input().value).toBe('typed');
  await wait(400);
  expect(editor.getConfig().name).toBe('typed');
  expect(input().value).toBe('typed');
});

test('field reused for another property neither shows nor overwrites the wrong value', async () => {
  editor.getProperty<StringProperty>(['slug']).set('slug');
  render(['name']);
  type('typed');
  render(['slug']);
  expect(input().value).toBe('slug');
  await wait(400);
  expect(editor.getConfig()).toMatchObject({ name: 'typed', slug: 'slug' });
  act(() => editor.getProperty<StringProperty>(['slug']).set('changed'));
  expect(input().value).toBe('changed');
});

test('numbers are stored as numbers', async () => {
  const path = ['style', 'typography', 'fontSize'];
  editor.getProperty<NumberProperty>(path).set(0);
  render(path);
  expect(input().value).toBe('0');
  type('1.5');
  await wait(400);
  expect(editor.getConfig().style.typography.fontSize).toBe(1.5);
  type('');
  await wait(400);
  expect(editor.getConfig().style.typography.fontSize).toBeUndefined();
});
