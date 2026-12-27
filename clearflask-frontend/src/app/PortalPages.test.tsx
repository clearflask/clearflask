// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import { SnackbarProvider } from 'notistack';
import React from 'react';
import ReactDOM from 'react-dom';
import { act, Simulate } from 'react-dom/test-utils';
import { Provider } from 'react-redux';
import { MemoryRouter, Route, Switch } from 'react-router-dom';
import { createStore } from 'redux';
import * as Client from '../api/client';
import { getSearchKey, reducers, Status } from '../api/server';
import DynamicMuiIcon from '../common/icon/DynamicMuiIcon';
import { applyPostLabels, postSearchToLabels, restrictSearchToExplorerTags } from '../common/search/searchUtil';
import { escapeRoutePath } from '../common/util/routerUtil';
import { LandingLink } from './AppDynamicPage';
import BasePage from './BasePage';
import LogIn from './comps/LogIn';
import TemplateLiquid from './comps/TemplateLiquid';
import TransactionList from './comps/TransactionList';
import Header from './Header';
import NotificationButton from './NotificationButton';
import PageFeedback from './PageFeedback';
import SetAppFavicon from './SetAppFavicon';

const mockPanelPost = jest.fn();
jest.mock('./comps/PanelPost', () => (props: any) => { mockPanelPost(props); return null; });
jest.mock('./comps/PostCreateForm', () => ({
  __esModule: true,
  default: (props: any) => <button onClick={() => props.searchSimilar('how to')}>Type</button>,
  getCategoryOptions: () => [{}],
}));
jest.mock('../common/util/detectEnv', () => ({ ...jest.requireActual('../common/util/detectEnv'), isProd: () => true, isSelfHostLike: () => false }));
jest.mock('./utils/TimeAgoI18n', () => () => null);

let container: HTMLDivElement;
let dispatcher: any;
const server = { getProjectId: () => 'project', dispatch: () => Promise.resolve(dispatcher) } as any;
const flush = async () => { await act(async () => { await new Promise(resolve => setTimeout(resolve, 0)); }); };
const page = (slug: string, extra: object = {}) => ({ pageId: `id-${slug}`, slug, name: slug || 'Home', ...extra });
const stateOf = (conf: object = {}, state: object = {}): any => ({
  conf: {
    status: Status.FULFILLED,
    conf: { name: 'Acme', slug: 'acme', layout: { pages: [page('')], menu: [] }, style: { whitelabel: {} }, users: {}, content: { categories: [] }, ...conf },
  },
  users: { loggedIn: {} },
  settings: {},
  credits: { transactionSearch: {}, myBalance: {} },
  notifications: { notificationSearch: {} },
  ...state,
});
const setup = (element: React.ReactNode, initialState: any = stateOf(), path = '/') => {
  const store = createStore((state: any = initialState, action: any) => action.type === 'set' ? action.state : state);
  let history: any;
  act(() => {
    ReactDOM.render(<Provider store={store}><SnackbarProvider><MemoryRouter initialEntries={[path]}><Route render={props => { history = props.history; return element; }} /></MemoryRouter></SnackbarProvider></Provider>, container);
  });
  return { history, set: (state: any) => act(() => { store.dispatch({ type: 'set', state }); }) };
};
const find = (label: string, selector = 'button, a, li') => Array.from(document.querySelectorAll<HTMLElement>(selector))
  .find(element => element.textContent?.trim() === label);
const click = (element: HTMLElement, init: object = {}) => act(() => { element.dispatchEvent(new MouseEvent('click', { bubbles: true, cancelable: true, button: 0, ...init })); });

beforeEach(() => {
  container = document.createElement('div');
  document.body.appendChild(container);
  // Missing in jsdom, needed by withMobileDialog
  window.matchMedia = (query => ({ matches: true, media: query, addListener: () => { }, removeListener: () => { } })) as any;
  mockPanelPost.mockClear();
});
afterEach(() => {
  act(() => { ReactDOM.unmountComponentAtNode(container); });
  container.remove();
});

describe('page slug in a route', () => {
  test.each(['ideas(+)', 'a(*)', 'faq (new)', 'a:b', 'roadmap', 'v1.0', 'docs/intro'])('%s matches literally', slug => {
    setup((
      <Switch>
        <Route exact path={`/:embed(embed)?/${escapeRoutePath(slug)}`} render={() => 'custom'} />
        <Route exact path='/' render={() => 'home'} />
      </Switch>
    ), undefined, `/${slug}`);
    expect(container.textContent).toBe('custom');
  });
  test('does not break other pages', () => {
    setup((
      <Switch>
        <Route exact path={`/:embed(embed)?/${escapeRoutePath('faq(?)')}`} render={() => 'custom'} />
        <Route exact path='/' render={() => 'home'} />
      </Switch>
    ));
    expect(container.textContent).toBe('home');
  });
});

describe('custom template', () => {
  test('follows the signed in user', async () => {
    const { set } = setup(<TemplateLiquid template='{% if loggedInUser %}Hi {{ loggedInUser.name }}{% else %}Log in{% endif %}' />);
    await flush();
    expect(container.textContent).toBe('Log in');
    set(stateOf({}, { users: { loggedIn: { user: { name: 'Bob' } } } }));
    await flush();
    expect(container.textContent).toBe('Hi Bob');
  });
  test('keeps its scripts working after an update', async () => {
    const onError = jest.fn();
    window.addEventListener('error', onError);
    // jsdom does not run scripts of a contextual fragment, browsers do
    const createContextualFragment = Range.prototype.createContextualFragment;
    Range.prototype.createContextualFragment = function (html) {
      const fragment = createContextualFragment.call(this, html);
      fragment.querySelectorAll('script').forEach(parsed => {
        const script = document.createElement('script');
        script.id = parsed.id;
        script.text = parsed.text;
        parsed.replaceWith(script);
      });
      return fragment;
    };
    try {
      const { set } = setup(<TemplateLiquid template={`<button>{{ loggedInUser.name }}</button><b></b><script id="s">
        const btn = document.querySelector('button'); let clicks = 0; class Menu { }
        function increment() { document.querySelector('b').textContent = ++clicks; }
        btn.addEventListener('click', () => increment()); // end</script><script>increment()</script>`} />);
      await flush();
      for (const name of ['Bob', 'Alice']) {
        set(stateOf({}, { users: { loggedIn: { user: { name } } } }));
        await flush();
        expect(container.querySelector('button')!.textContent).toBe(name);
        expect(container.querySelector('b')!.textContent).toBe('1');
        click(container.querySelector('button')!);
        expect(container.querySelector('b')!.textContent).toBe('2');
        expect(container.querySelectorAll('#s').length).toBe(1);
      }
      expect(onError).not.toHaveBeenCalled();
    } finally {
      Range.prototype.createContextualFragment = createContextualFragment;
      window.removeEventListener('error', onError);
    }
  });
  test('knows the home page', async () => {
    setup(<TemplateLiquid template='{{ page.name }}' customPageSlug='' />);
    await flush();
    expect(container.textContent).toBe('Home');
  });
  test('page footer is shown on the home page', async () => {
    setup(<BasePage showFooter customPageSlug='' pageSlug='' />, stateOf({
      style: { whitelabel: {}, templates: { footer: 'global', pageFooters: [{ pageId: 'id-', template: 'home footer' }] } },
    }));
    await flush();
    expect(container.textContent).toContain('home footer');
    expect(container.textContent).not.toContain('global');
  });
});

test.each([
  ['Ideas', 'Ideas | Acme'],
  [undefined, 'Acme'],
])('home page title %s', (pageTitle, expected) => {
  setup(<BasePage customPageSlug='' pageSlug='' />, stateOf({ layout: { pages: [page('', { pageTitle })], menu: [] } }));
  expect(document.title).toBe(expected);
});

describe('menu', () => {
  const layout = (menu: object[]) => stateOf({ layout: { pages: [page('', { icon: undefined }), page('roadmap'), page('changelog')], menu } });
  const renderHeader = (menu: object[]) => setup(<Header server={server} pageSlug='' pageChanged={jest.fn()} />, layout(menu));

  test('tab adds a single history entry', () => {
    const { history } = renderHeader([{ menuId: 'm', pageIds: ['id-roadmap'] }]);
    click(find('roadmap')!);
    expect(history.entries.map(entry => entry.pathname)).toEqual(['/', '/roadmap']);
  });
  test('opening a tab in a new window keeps the current page', () => {
    const { history } = renderHeader([{ menuId: 'm', pageIds: ['id-roadmap'] }]);
    click(find('roadmap')!, { ctrlKey: true });
    expect(history.length).toBe(1);
  });
  test('dropdown without a title is labelled by its first page and adds a single history entry', () => {
    const { history } = renderHeader([{ menuId: 'm', pageIds: ['id-roadmap', 'id-changelog'] }]);
    const dropdown = container.querySelector<HTMLElement>('[aria-haspopup=listbox]')!;
    expect(dropdown.textContent).toBe('roadmap');
    act(() => { Simulate.mouseDown(dropdown, { button: 0 }); });
    const item = find('changelog', 'a')!;
    expect(item.getAttribute('href')).toBe('/changelog');
    click(item);
    expect(history.entries.map(entry => entry.pathname)).toEqual(['/', '/changelog']);
  });
});

test('landing link to the home page is shown', () => {
  setup(<LandingLink server={server} config={stateOf().conf.conf} link={{ title: 'Feedback', linkToPageId: 'id-' } as any} />);
  expect(container.querySelector('a')!.getAttribute('href')).toBe('/');
});

test.each(['Looks3', 'Home'])('icon %s is shown', async name => {
  setup(<DynamicMuiIcon name={name} />);
  for (let i = 0; i < 20 && !container.querySelector('path'); i++) await flush();
  await flush();
  expect(container.querySelector('svg')?.style.visibility).toBe('');
});

test.each([
  ['acme.com/logo.png', 'https://acme.com/logo.png'],
  ['http://acme.com/logo.png', 'http://acme.com/logo.png'],
])('favicon from logo %s', (logoUrl, expected) => {
  const favicon = document.createElement('link');
  favicon.id = 'favicon';
  document.head.appendChild(favicon);
  try {
    setup(<SetAppFavicon />, stateOf({ logoUrl }));
    expect(favicon.getAttribute('href')).toBe(expected);
  } finally {
    favicon.remove();
  }
});

describe('sign up', () => {
  const code = 'Ab-9_cdefghijklmnopqrs';
  const fill = (input: Element, value: string) => {
    (input as HTMLInputElement).value = value;
    act(() => { Simulate.change(input); });
  };
  const renderLogIn = (notificationMethods: object) => {
    const onLoggedInAndClose = jest.fn();
    setup(<LogIn server={server} open inline onLoggedInAndClose={onLoggedInAndClose} />,
      stateOf({ users: { onboarding: { accountFields: {}, notificationMethods } } }));
    return onLoggedInAndClose;
  };
  test.each([
    ['requiresEmailVerification', 'emailVerification'],
    ['requiresEmailLogin', 'emailLoginToken'],
  ])('%s accepts the whole emailed code', async (requirement, inputId) => {
    dispatcher = {
      userCreate: jest.fn().mockResolvedValueOnce({ [requirement]: true }).mockResolvedValue({ user: { userId: 'user' } }),
      userLogin: jest.fn().mockResolvedValue({ userId: 'user' }),
    };
    const onLoggedInAndClose = renderLogIn({ email: { mode: 'SignupAndLogin', password: 'None', verification: 'Required' } });
    fill(container.querySelector('input[type=email]')!, 'bob@example.com');
    click(find('Continue', 'button')!);
    await flush();
    fill(document.getElementById(inputId)!, ` ${code} `);
    const buttons = Array.from(document.querySelectorAll<HTMLElement>('button')).filter(b => b.textContent === 'Continue');
    click(buttons[buttons.length - 1]);
    await flush();
    if (inputId === 'emailVerification') {
      expect(dispatcher.userCreate.mock.calls[1][0].userCreate).toMatchObject({ email: 'bob@example.com', emailVerification: code });
    } else {
      expect(dispatcher.userLogin.mock.calls[0][0].userLogin).toEqual({ email: 'bob@example.com', token: code });
    }
    expect(onLoggedInAndClose).toHaveBeenCalledWith('user');
  });
  test('guest does not need the password required for email', () => {
    renderLogIn({ email: { mode: 'SignupAndLogin', password: 'Required' }, anonymous: { onlyShowIfPushNotAvailable: false } });
    click(find('Guest', '[role=button]')!);
    expect((find('Continue', 'button') as HTMLButtonElement).disabled).toBe(false);
    click(find('Email', '[role=button]')!);
    expect((find('Continue', 'button') as HTMLButtonElement).disabled).toBe(true);
  });
});

test('transaction history walks back from the current balance and reloads once cleared', async () => {
  dispatcher = { transactionSearch: jest.fn().mockResolvedValue({}) };
  const transactions = [
    { transactionId: '3', amount: 10, transactionType: Client.TransactionType.Vote, targetId: 'post' },
    { transactionId: '2', amount: 100, transactionType: Client.TransactionType.Adjustment },
    { transactionId: '1', amount: 50, transactionType: Client.TransactionType.Income },
  ].map(t => ({ ...t, created: new Date(), userId: 'user' }));
  const users = { loggedIn: { status: Status.FULFILLED, user: { userId: 'user' } } };
  const conf = { users: { credits: { formats: [] } } };
  const cleared = stateOf(conf, { users, credits: { transactionSearch: {}, myBalance: { balance: 140 } } });
  const { set } = setup(<TransactionList server={server} />, cleared);
  await flush();
  const searchKey = getSearchKey({});
  set(stateOf(conf, { users, credits: { transactionSearch: { status: Status.FULFILLED, searchKey, transactions }, myBalance: { balance: 140 } } }));
  const balances = Array.from(container.querySelectorAll('tbody tr')).map(row => row.lastElementChild!.textContent);
  expect(balances).toEqual(['140', '150', '50']);
  const amounts = Array.from(container.querySelectorAll('tbody tr')).map(row => row.lastElementChild!.previousElementSibling!.textContent);
  expect(amounts).toEqual(['(-10)', '100', '50']);
  expect(find('View')!.getAttribute('href')).toBe('/post/post');
  await flush();
  expect(dispatcher.transactionSearch).toHaveBeenCalledTimes(1);
  set(cleared);
  await flush();
  expect(dispatcher.transactionSearch).toHaveBeenCalledTimes(2);
});

test('notification bell stays while there are more notifications and loads them', async () => {
  dispatcher = { notificationSearch: jest.fn().mockResolvedValue({}) };
  const users = { loggedIn: { status: Status.FULFILLED, user: { userId: 'user' } } };
  const state = (notifications: object[], cursor?: string) => stateOf({}, { users, notifications: { notificationSearch: { status: Status.FULFILLED, notifications, cursor } } });
  const { set } = setup(<NotificationButton server={server} />, state([{ notificationId: 'n' }], 'next'));
  expect(dispatcher.notificationSearch).not.toHaveBeenCalled();
  set(state([], 'next'));
  await flush();
  expect(dispatcher.notificationSearch).toHaveBeenCalledTimes(1);
  expect(dispatcher.notificationSearch).toHaveBeenCalledWith({ projectId: 'project', cursor: 'next' });
  expect(container.querySelector('.MuiCollapse-hidden')).toBeNull();
});

test('clearing all notifications leaves nothing to load', () => {
  const state: any = { users: {}, notifications: { notificationSearch: { status: Status.FULFILLED, notifications: [{ notificationId: 'n' }], cursor: 'next' } } };
  const { notificationSearch } = reducers(state, { type: Client.notificationClearAllActionStatus.Fulfilled } as any).notifications;
  expect(notificationSearch.notifications).toEqual([]);
  expect(notificationSearch.cursor).toBeUndefined();
});

describe('explorer limited to a tag', () => {
  const config: any = {
    content: {
      categories: [{
        categoryId: 'c', name: 'c', workflow: { statuses: [] }, tagging: {
          tags: ['bug', 'idea', 'question', 'windows', 'ungrouped'].map(tagId => ({ tagId, name: tagId })),
          tagGroups: [{ tagGroupId: 'type', name: 'Type', tagIds: ['bug', 'idea', 'question'], maxRequired: 1 }, { tagGroupId: 'platform', name: 'Platform', tagIds: ['windows'] }],
        },
      }],
    },
  };
  const select = (search: object, value: string) => {
    const explorer: any = { allowSearch: { enableSearchByTag: true }, search };
    return restrictSearchToExplorerTags(explorer, applyPostLabels(config, explorer, { restrictTagIds: ['previous'] }, [value]));
  };
  test.each([
    [['bug']],
    [['bug', 'idea']],
    [['ungrouped']],
  ])('keeps the limit to %s when another tag is selected', filterTagIds => {
    expect(select({ filterTagIds }, 'Tag:windows')).toEqual({ filterTagIds: ['windows'], restrictTagIds: filterTagIds });
    expect(select({ filterTagIds, invertTag: true }, 'Tag:windows')).toEqual({ filterTagIds: [...filterTagIds, 'windows'] });
  });
  test('can be narrowed to one of its tags', () => {
    expect(select({ filterTagIds: ['bug', 'idea'] }, 'Tag:idea')).toEqual({ filterTagIds: ['idea'], restrictTagIds: ['bug', 'idea'] });
  });
  test('leaves other searches alone', () => {
    expect(select({ filterTagIds: ['bug'] }, 'Sort:New')).toEqual({ sortBy: 'New' });
    expect(select({}, 'Tag:windows')).toEqual({ filterTagIds: ['windows'] });
  });
  test.each<[object, string[]]>([
    [{ filterTagIds: ['bug', 'idea'] }, ['bug', 'idea', 'windows']],
    [{ filterTagIds: ['bug', 'idea'], invertTag: true }, ['question', 'windows']],
    [{ filterTagIds: ['bug'] }, ['windows']],
    [{}, ['bug', 'idea', 'question', 'windows']],
  ])('%j offers only tags that can match', (search, expected) => {
    const explorer: any = { allowSearch: { enableSearchByTag: true }, search: { sortBy: 'New', ...search } };
    expect(postSearchToLabels(config, explorer, {}).options.map(o => o.label)).toEqual(expected);
  });
});

test('help articles are searched while typing feedback', () => {
  const panel = { search: { filterCategoryIds: ['help'] }, display: {}, hideIfEmpty: true };
  setup(<PageFeedback server={server} pageFeedback={{ categoryId: 'c', help: { panel } } as any} />,
    stateOf({ users: { onboarding: { accountFields: {}, notificationMethods: {} } } }));
  expect(mockPanelPost).not.toHaveBeenCalled();
  click(find('Type')!);
  expect(mockPanelPost).toHaveBeenCalledWith(expect.objectContaining({ panel, searchOverride: { searchText: 'how to' } }));
});

