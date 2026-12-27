// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
/* eslint-disable no-script-url */
import React from 'react';
import ReactDOM from 'react-dom';
import { renderToString } from 'react-dom/server';
import { act, Simulate } from 'react-dom/test-utils';
import { MemoryRouter } from 'react-router-dom';
import App from './App';
import { LandingLink, PageTitleDescription } from './AppDynamicPage';
import LogIn from './comps/LogIn';
import TemplateLiquid from './comps/TemplateLiquid';
import { HeaderLogo } from './Header';
import { CookieConsenter } from './utils/CookieConsenter';
import CustomerExternalTrackers from './utils/CustomerExternalTrackers';
import IntercomWrapperCustomer from '../site/IntercomWrapperCustomer';
import { Provider } from 'react-redux';
import { SnackbarProvider } from 'notistack';
import { Status } from '../api/server';
import { isProd, isSelfHostLike } from '../common/util/detectEnv';
import windowIso from '../common/windowIso';
const mockLiquid = jest.fn();
jest.mock('react-liquid', () => ({ ReactLiquid: (props: any) => { mockLiquid(props.template); return props.render({ __html: '<b>template</b>' }); } }));
jest.mock('dangerously-set-html-content', () => ({ __esModule: true, default: (props: any) => props.html }));
jest.mock('../common/util/detectEnv', () => ({ ...jest.requireActual('../common/util/detectEnv'), isProd: jest.fn(), isSelfHostLike: jest.fn() }));

let container: HTMLDivElement;
const parentDomain = windowIso.parentDomain;
beforeEach(() => {
  container = document.createElement('div'); document.body.appendChild(container);
  (isProd as jest.Mock).mockReturnValue(true); (isSelfHostLike as jest.Mock).mockReturnValue(false); mockLiquid.mockClear();
});
afterEach(() => { act(() => { ReactDOM.unmountComponentAtNode(container); }); container.remove(); windowIso.parentDomain = parentDomain; windowIso.isSsr = false; });
const render = (element: any) => act(() => { ReactDOM.render(<MemoryRouter>{element}</MemoryRouter>, container); });
const storeOf = (state: any) => ({ getState: () => state, subscribe: () => () => { }, dispatch: jest.fn() } as any);
const server = { getProjectId: () => 'project' } as any;

test('page description is sanitized', () => {
  render(<PageTitleDescription page={{ description: '<p>hello</p><img src="x" onerror="alert(1)">' } as any} />);
  expect(container.textContent).toBe('hello');
  expect(container.innerHTML).not.toContain('onerror');
});

describe('server-rendered page description', () => {
  const page = <MemoryRouter><PageTitleDescription page={{ title: 'title', description: '<p>hello</p><img src="x" onerror="alert(1)">' } as any} /></MemoryRouter>;
  const renderSsr = () => {
    windowIso.isSsr = true as any;
    try { return renderToString(page); } finally { windowIso.isSsr = false; }
  };
  test('is left to the browser on the parent domain', () => {
    windowIso.parentDomain = window.location.hostname;
    const html = renderSsr();
    expect(html).toContain('title');
    expect(html).not.toContain('hello');
    expect(html).not.toContain('onerror');

    const error = jest.spyOn(console, 'error');
    container.innerHTML = html;
    act(() => { ReactDOM.hydrate(page, container); });
    expect(error.mock.calls.filter(([message]) => /did not match|Expected server HTML/.test(message))).toEqual([]);
    error.mockRestore();
    expect(container.querySelector('p')!.textContent).toBe('hello');
    expect(container.innerHTML).not.toContain('onerror');
  });
  test('is kept on the portal', () => {
    expect(renderSsr()).toContain('<p>hello</p>');
  });
  test('is kept on self-host', () => {
    windowIso.parentDomain = window.location.hostname;
    (isSelfHostLike as jest.Mock).mockReturnValue(true);
    expect(renderSsr()).toContain('<p>hello</p>');
  });
});

test('landing link only renders safe URLs', () => {
  const href = (url: string) => {
    render(<LandingLink server={server} link={{ title: 'link', url } as any} />);
    return container.querySelector('a')?.getAttribute('href');
  };
  expect(href('https://example.com')).toBe('https://example.com');
  expect(href('mailto://support@example.com')).toBe('mailto://support@example.com');
  expect(href('javascript:alert(1)')).toBeUndefined();
});

test('header website is always a web link', () => {
  const href = (website: string) => {
    render(<HeaderLogo suppressLogoLink config={{ name: 'name', website } as any} />);
    return container.querySelector('a')!.getAttribute('href');
  };
  expect(href('example.com')).toBe('https://example.com');
  expect(href('http://example.com')).toBe('http://example.com');
  expect(href('javascript:alert(1)//https://x')).toBe('https://javascript:alert(1)//https://x');
});

describe('custom template', () => {
  const renderTemplate = () => render(
    <Provider store={storeOf({ conf: { status: Status.FULFILLED, conf: { slug: 'slug', layout: { pages: [] } } }, users: { loggedIn: {} } })}>
      <TemplateLiquid template='{{ config.slug }}' />
    </Provider>
  );
  test('is not evaluated on the dashboard', () => {
    windowIso.parentDomain = window.location.hostname;
    renderTemplate();
    expect(mockLiquid).not.toHaveBeenCalled();
    expect(container.textContent).toContain('Custom template is not shown in preview');
    expect(container.querySelector('a')!.getAttribute('href')).toBe('http://slug.localhost');
  });
  test('is rendered on the portal', () => {
    renderTemplate();
    expect(mockLiquid).toHaveBeenCalledWith('{{ config.slug }}');
    expect(container.textContent).toBe('<b>template</b>');
  });
});

describe('external login', () => {
  const open = jest.spyOn(window, 'open').mockImplementation(() => null);
  beforeEach(() => {
    open.mockClear();
    // Missing in jsdom, needed by withMobileDialog
    window.matchMedia = (query => ({ matches: true, media: query, addListener: () => { }, removeListener: () => { } })) as any;
  });
  const clickLogin = (notificationMethods: any) => {
    render(
      <Provider store={storeOf({ conf: { conf: { name: 'name', users: { onboarding: { accountFields: {}, notificationMethods } } } }, users: { loggedIn: {} }, settings: {} })}>
        <SnackbarProvider>
          <LogIn server={server} open inline onLoggedInAndClose={jest.fn()} />
        </SnackbarProvider>
      </Provider>
    );
    const button = Array.from(container.querySelectorAll('button')).find(b => b.textContent === 'Open')!;
    act(() => { Simulate.click(button); });
  };
  test('refuses script URLs and does not wait for a result', () => {
    clickLogin({ sso: { redirectUrl: 'javascript:alert(1)//<return_uri>' } });
    expect(open).not.toHaveBeenCalled();
    expect(document.body.textContent).toContain('This login option has an invalid URL configured');
    expect(document.body.textContent).not.toContain('Awaiting confirmation');
  });
  test('refuses OAuth script URLs', () => {
    clickLogin({ oauth: [{ oauthId: 'o', buttonTitle: 'o', clientId: 'c', authorizeUrl: 'javascript:alert(1)//' }] });
    expect(open).not.toHaveBeenCalled();
    expect(document.body.textContent).toContain('This login option has an invalid URL configured');
  });
  test('opens web URLs with the return address filled in', () => {
    clickLogin({ sso: { redirectUrl: 'https://example.com/login?r=<return_uri>' } });
    expect(open.mock.calls[0][0]).toBe('https://example.com/login?r=http://localhost/sso');
  });
});

test.each([true, false])('third-party scripts of the project load only on the portal (preview: %s)', isInsideContainer => {
  const contains = (node: any, type: any): boolean => Array.isArray(node)
    ? node.some(child => contains(child, type))
    : !!node && (node.type === type || contains(node.props?.children, type));
  const tree = App.prototype.render.call({
    props: { isInsideContainer },
    uniqId: 'id',
    pageChanged: jest.fn(),
    server: { getProjectId: () => 'project', getStore: () => storeOf({ conf: { status: Status.FULFILLED } }) },
  } as any);
  [CookieConsenter, CustomerExternalTrackers, IntercomWrapperCustomer].forEach(type => expect(contains(tree, type)).toBe(!isInsideContainer));
});
