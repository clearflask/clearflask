// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import React from 'react';
import ReactDOM from 'react-dom';
import { act } from 'react-dom/test-utils';
import MarkdownElement from './MarkdownElement';

let container: HTMLDivElement;
const render = (text: string, untrusted?: { trustedHost?: string }) => act(() => {
  ReactDOM.render(<MarkdownElement text={text} untrusted={untrusted} />, container);
});
beforeEach(() => { container = document.createElement('div'); document.body.appendChild(container); });
afterEach(() => { act(() => { ReactDOM.unmountComponentAtNode(container); }); container.remove(); });

test.each([
  '![a](https://other.example/p?d=1)',
  '![a](https://other.example/p?d=1',
  '[![a](https://other.example/p?d=1)](https://other.example)',
  '<img src="https://other.example/p" srcset="https://other.example/p 2x">',
  '<svg><image href="https://other.example/p" xlink:href="https://other.example/p"></image></svg>',
  '<video poster="https://other.example/p"><source src="https://other.example/p"></video>',
  '<div style="background:url(https://other.example/p)">a</div><table background="https://other.example/p"><tr><td>a</td></tr></table>',
  '<style>@import "https://other.example/p";</style><link rel="stylesheet" href="https://other.example/p">',
  '<input type="image" src="https://other.example/p">',
])('untrusted text loads nothing: %s', text => {
  render(text, {});
  expect(container.querySelector('img,picture,source,video,audio,svg,image,style,link,input,iframe,object,embed')).toBeNull();
  expect(container.querySelector('[src],[srcset],[poster],[style],[background]')).toBeNull();
});

test('untrusted text keeps formatting', () => {
  render('# Title\n\n**bold** `code`\n\n- item\n\n| a |\n|---|\n| b |\n\n```js\nconst a = 1;\n```', {});
  ['h1', 'strong', 'code', 'li', 'td', 'pre'].forEach(tag => expect(container.querySelector(tag)).not.toBeNull());
  expect(container.querySelector('h1')!.textContent!.trim()).toBe('Title');
  expect(container.querySelector('a')).toBeNull();
});

test('untrusted links reveal their destination unless trusted', () => {
  render('[post](https://my.example/post/1) [good.example](https://good.example@other.example/) <https://other.example/a> [x](javascript:alert(1))', { trustedHost: 'my.example' });
  const links = Array.from(container.querySelectorAll('a[href]'));
  expect(links.map(l => l.textContent)).toEqual(['post', 'good.example (other.example)', 'https://other.example/a']);
  links.forEach(l => expect(l.getAttribute('rel')).toContain('noopener'));
});

test('trusted text keeps images and heading anchors', () => {
  render('# Title\n\n![a](https://other.example/p)');
  expect(container.querySelector('img')).not.toBeNull();
  expect(container.querySelector('h1 svg')).not.toBeNull();
});
