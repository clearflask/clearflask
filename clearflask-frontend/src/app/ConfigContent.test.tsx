// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
/* eslint-disable no-script-url */
import i18next from 'i18next';
import React from 'react';
import ReactDOM from 'react-dom';
import { renderToString } from 'react-dom/server';
import { act, Simulate } from 'react-dom/test-utils';
import { I18nextProvider } from 'react-i18next';
import { MemoryRouter } from 'react-router-dom';
import App, { AppRoot } from './App';
import { LandingLink, PageTitleDescription } from './AppDynamicPage';
import LogIn from './comps/LogIn';
import TemplateLiquid from './comps/TemplateLiquid';
import { HeaderLogo } from './Header';
import { CookieConsenter } from './utils/CookieConsenter';
import CustomerExternalTrackers from './utils/CustomerExternalTrackers';
import IntercomWrapperCustomer from '../site/IntercomWrapperCustomer';
import { Provider } from 'react-redux';
import { SnackbarProvider } from 'notistack';
import { createStore } from 'redux';
import * as Client from '../api/client';
import { errorSubscribers, reducers, Status } from '../api/server';
import WebNotification from '../common/notification/webNotification';
import { detectEnv, Environment, isProd, isSelfHostLike } from '../common/util/detectEnv';
import { OAuthFlow } from '../common/util/oauthUtil';
import windowIso from '../common/windowIso';
import { ProjectForcedLanguageDetection } from '../i18n';
import PrivateProjectLogin from './utils/PrivateProjectLogin';
import ServerErrorNotifier from './utils/ServerErrorNotifier';
const mockLiquid = jest.fn();
jest.mock('react-liquid', () => ({ ReactLiquid: (props: any) => { mockLiquid(props.template); return props.render({ __html: '<b>template</b>' }); } }));
jest.mock('dangerously-set-html-content', () => ({ __esModule: true, default: (props: any) => props.html }));
jest.mock('../common/util/detectEnv', () => ({ ...jest.requireActual('../common/util/detectEnv'), isProd: jest.fn(), isSelfHostLike: jest.fn(), detectEnv: jest.fn() }));

let container: HTMLDivElement;
const parentDomain = windowIso.parentDomain;
beforeEach(() => {
  container = document.createElement('div'); document.body.appendChild(container);
  (isProd as jest.Mock).mockReturnValue(true); (isSelfHostLike as jest.Mock).mockReturnValue(false); (detectEnv as jest.Mock).mockReturnValue(Environment.PRODUCTION); mockLiquid.mockClear();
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
  test.each([['the parent domain', false], ['self-host', true]])('is left to the browser on %s', (_, isSelfHost) => {
    (isSelfHostLike as jest.Mock).mockReturnValue(isSelfHost);
    if (!isSelfHost) windowIso.parentDomain = window.location.hostname;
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
  test('continues OAuth of an embedded portal in a popup and offers to leave the embedding page', () => {
    const self = jest.spyOn(windowIso as any, 'self', 'get').mockReturnValue({});
    try {
      clickLogin({ oauth: [{ oauthId: 'o', buttonTitle: 'o', clientId: 'c', authorizeUrl: 'https://example.com/authorize' }] });
      expect(open.mock.calls[0][0]).toBe('http://localhost/oauth?oauthStart=o');
      expect(document.body.textContent).toContain('Open this page in its own tab');
    } finally {
      self.mockRestore();
    }
  });
});

describe('embedded private portal', () => {
  const bindStatus = Client.configAndUserBindSlugActionStatus;
  const setup = () => {
    window.matchMedia = (query => ({ matches: true, media: query, addListener: () => { }, removeListener: () => { } })) as any;
    jest.spyOn(windowIso as any, 'self', 'get').mockReturnValue({});
    jest.spyOn(window, 'open').mockImplementation(() => null);
    const store = createStore(reducers as any);
    const bind = jest.fn().mockResolvedValue({});
    const act_ = (type: string, payload?: any) => act(() => { store.dispatch({ type, payload, meta: { request: {} } } as any); });
    act_(Client.configBindSlugActionStatus.Fulfilled, {
      projectId: 'project', onboardBefore: {
        visibility: Client.OnboardingVisibilityEnum.Private, accountFields: {},
        notificationMethods: { oauth: [{ oauthId: 'o', buttonTitle: 'o', clientId: 'c', authorizeUrl: 'https://example.com/authorize' }] },
      },
    });
    render(
      <Provider store={store}>
        <SnackbarProvider>
          <PrivateProjectLogin slug='slug' server={{ ...server, dispatch: async () => ({ configAndUserBindSlug: bind }) }}><p>content</p></PrivateProjectLogin>
        </SnackbarProvider>
      </Provider>
    );
    return { bind, dispatch: act_ };
  };
  const text = () => document.body.textContent;
  const click = (label: string) => act(() => {
    Simulate.click(Array.from(document.querySelectorAll('button')).find(b => b.textContent === label)!);
  });
  const comeBack = () => act(async () => { document.dispatchEvent(new Event('visibilitychange')); });
  afterEach(() => { jest.restoreAllMocks(); });

  test('offers to sign in once it is known that nobody is, and keeps offering it', () => {
    const { dispatch } = setup();
    dispatch(bindStatus.Pending);
    expect(text()).not.toContain('Project is private');
    dispatch(bindStatus.Rejected, {});
    expect(text()).toContain('Project is private');
    dispatch(bindStatus.Pending);
    expect(text()).toContain('Project is private');
  });
  test('checks for a sign-in only until it is cancelled', async () => {
    const { bind, dispatch } = setup();
    dispatch(bindStatus.Rejected, {});
    click('Open');
    await comeBack();
    expect(bind).toHaveBeenCalledTimes(1);
    click('Cancel');
    await comeBack();
    expect(bind).toHaveBeenCalledTimes(1);
  });
  test('checks for a sign-in only until someone is signed in, who stays if a check fails', async () => {
    const { bind, dispatch } = setup();
    dispatch(bindStatus.Rejected, {});
    click('Open');
    dispatch(bindStatus.Fulfilled, {
      projectId: 'project', user: { userId: 'me' },
      config: { version: '1', config: { projectId: 'project', name: 'name', users: { onboarding: { visibility: 'Private', notificationMethods: {} } } } },
    });
    expect(text()).toContain('content');
    await comeBack();
    expect(bind).not.toHaveBeenCalled();
    dispatch(bindStatus.Pending);
    dispatch(bindStatus.Rejected, {});
    expect(text()).toContain('content');
  });
});

test('text direction of the page follows the portal, but not a preview', () => {
  const i18n = i18next.createInstance();
  i18n.init({ lng: 'ar', resources: {}, initImmediate: false, react: { useSuspense: false } });
  const renderRoot = (isInsideContainer: boolean) => render(<I18nextProvider i18n={i18n}><AppRoot isInsideContainer={isInsideContainer} /></I18nextProvider>);
  renderRoot(true);
  expect(container.querySelector('div')!.dir).toBe('rtl');
  expect(document.documentElement.dir).toBe('');
  renderRoot(false);
  expect(document.documentElement.dir).toBe('rtl');
  act(() => { i18n.changeLanguage('de'); });
  expect(document.documentElement.dir).toBe('ltr');
  act(() => { ReactDOM.unmountComponentAtNode(container); });
  expect(document.documentElement.dir).toBe('');
});

describe('loading the portal', () => {
  const load = async (path: string, userBindResult: any, isInsideContainer?: boolean, browserPushPublicKey: string | undefined = 'key') => {
    window.history.replaceState(null, '', path);
    const dispatcher = { userBindSlug: jest.fn().mockResolvedValue(userBindResult), userUpdate: jest.fn() };
    const app = {
      props: { slug: 'slug', isInsideContainer, history: { replace: jest.fn() }, location: { pathname: '/oauth' } },
      server: {
        getProjectId: () => 'project',
        dispatch: async () => dispatcher,
        getStore: () => storeOf({ conf: {
          status: Status.FULFILLED, browserPushPublicKey,
          conf: { users: { onboarding: { notificationMethods: { oauth: [{ oauthId: 'o', clientId: 'c', authorizeUrl: 'https://example.com/authorize' }] } } } },
        } }),
      },
    };
    await App.prototype.initCsr.call(app as any);
    window.history.replaceState(null, '', '/');
    return { app, dispatcher };
  };
  test('popup of an embedded portal continues to the provider', async () => {
    const open = jest.spyOn(OAuthFlow.prototype, 'open').mockReturnValue(true);
    try {
      expect((await load('/oauth?oauthStart=o', {})).app.props.history.replace).not.toHaveBeenCalled();
      expect(open.mock.calls).toEqual([[expect.objectContaining({ oauthId: 'o' }), 'self']]);
      open.mockClear();
      expect((await load('/oauth?oauthStart=unknown', {})).app.props.history.replace).toHaveBeenCalledWith('/oauth');
      await load('/oauth?oauthStart=o', { user: { userId: 'me' } });
      await load('/oauth', {});
      expect(open).not.toHaveBeenCalled();
    } finally {
      open.mockRestore();
    }
  });
  test('renews notifications the server cannot send to', async () => {
    const renew = jest.spyOn(WebNotification.prototype, 'renewIfKeyChanged').mockResolvedValue('new');
    try {
      expect((await load('/', { user: { userId: 'me' } })).dispatcher.userUpdate).not.toHaveBeenCalled();
      expect((await load('/', { user: { userId: 'me', browserPush: true } })).dispatcher.userUpdate)
        .toHaveBeenCalledWith({ projectId: 'project', userId: 'me', userUpdate: { browserPushToken: 'new' } });
      expect(WebNotification.getInstance().serverPublicKey).toBe('key');
      renew.mockClear();
      await load('/', { user: { userId: 'me', browserPush: true } }, true, 'other');
      await load('/', { user: { userId: 'me', browserPush: true } }, false, '');
      expect(renew).not.toHaveBeenCalled();
      expect(WebNotification.getInstance().serverPublicKey).toBe('key');
    } finally {
      renew.mockRestore();
    }
  });
});

test('DNS record to add stays until it is dismissed', () => {
  jest.useFakeTimers();
  try {
    render(<SnackbarProvider><ServerErrorNotifier /></SnackbarProvider>);
    const notify = (message: string) => act(() => { errorSubscribers['ServerErrorNotifier'](message, true); });
    const dnsMessage = 'Custom domain was used before. To confirm you own it, add a TXT record in your DNS named _clearflask.feedback.example.com with value clearflask-verify=0123456789abcdef and try again';
    notify('Failed');
    notify(dnsMessage);
    expect(document.body.textContent).toContain('Failed');
    for (let i = 0; i < 5; i++) act(() => { jest.advanceTimersByTime(10000); });
    expect(document.body.textContent).not.toContain('Failed');
    expect(document.body.textContent).toContain(dnsMessage);
  } finally {
    jest.useRealTimers();
  }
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
  [CookieConsenter, CustomerExternalTrackers, IntercomWrapperCustomer, ProjectForcedLanguageDetection].forEach(type => expect(contains(tree, type)).toBe(!isInsideContainer));
});
