// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
import { CSSProperties } from '@material-ui/styles';
import { loadingBarReducer } from 'react-redux-loading-bar';
import { combineReducers, createStore, Store } from 'redux';
import * as ConfigEditor from '../common/config/configEditor';
import Cache from '../common/util/cache';
import { fetchWithCookieRecovery } from '../common/util/cookieRecovery';
import debounce from '../common/util/debounce';
import { detectEnv, Environment, isProd } from '../common/util/detectEnv';
import { htmlDataRetrieve } from '../common/util/htmlData';
import randomUuid from '../common/util/uuid';
import windowIso, { getSsrRequestContext, SsrRequestContext, StoresState, StoresStateSerializable } from '../common/windowIso';
import * as Admin from './admin';
import * as Client from './client';
import ServerAdmin from './serverAdmin';
import ServerMock from './serverMock';
import { getCastleApiMiddleware } from '../site/Castle';

export type Unsubscribe = () => void;
export type ErrorSubscriber = ((errorMsg: string, isUserFacing: boolean) => void);
export type ErrorSubscribers = { [subscriberId: string]: ErrorSubscriber };
export const errorSubscribers: ErrorSubscribers = {};
export type ChallengeSubscriber = ((challenge: string) => Promise<string | undefined>);
export type ChallengeSubscribers = { [subscriberId: string]: ChallengeSubscriber };
export const challengeSubscribers: ChallengeSubscribers = {};

export interface DispatchProps {
  ssr?: boolean;
  ssrStatusPassthrough?: boolean;
  ssrRequestContext?: SsrRequestContext; // required if dispatching after an await
  debounce?: boolean | number; // optionally set to expiry in ms
}

export const ignoreSearchKeys = 'ignoreSearchKeys';

export enum Status {
  PENDING = 'PENDING',
  FULFILLED = 'FULFILLED',
  REJECTED = 'REJECTED',
}

export type AllActions = Admin.Actions | Client.Actions
  | updateSettingsAction
  | ideaSearchResultRemoveIdeaAction | ideaSearchResultAddIdeaAction
  | draftSearchResultAddDraftAction;

export class Server {
  static storesState: StoresState | undefined;

  readonly store: Store<ReduxState, AllActions>;
  readonly dispatcherClient: Client.Dispatcher;
  readonly dispatcherAdmin: Admin.Dispatcher;
  readonly dispatchDebounceCache = new Cache(1000);
  dispatchDebounceUser?: Client.UserMe;

  // NOTE: If creating multiple projects, only one project can have projectId undefined
  // and is conside
  constructor(projectId?: string, settings?: StateSettings, apiOverride?: Client.ApiInterface & Admin.ApiInterface) {
    const projectStoreId = projectId || windowIso.location.hostname;
    const storeMiddleware = ServerAdmin.createStoreMiddleware(true, projectStoreId);
    if (windowIso.isSsr) {
      windowIso.storesState.serverStores = windowIso.storesState.serverStores || {};
      windowIso.storesState.serverStores[projectStoreId] = windowIso.storesState.serverStores[projectStoreId]
        || createStore(reducers, Server.initialState(projectId, settings), storeMiddleware);
      this.store = windowIso.storesState.serverStores[projectStoreId];
    } else {
      const ssrState = (htmlDataRetrieve('__SSR_STORE_INITIAL_STATE__') as StoresStateSerializable | undefined)?.serverStores?.[projectStoreId];
      this.store = createStore(reducers, ssrState ? withoutFailedRequests(ssrState) : Server.initialState(projectId, settings), storeMiddleware);
    }

    const castleMiddleware = getCastleApiMiddleware()
    const apiConf: Client.ConfigurationParameters = {
      fetchApi: fetchWithCookieRecovery(windowIso.fetch.bind(windowIso)),
      basePath: Server.augmentApiBasePath(Client.BASE_PATH),
      middleware: !!castleMiddleware ? [castleMiddleware] : [],
    };
    if (detectEnv() === Environment.DEVELOPMENT_FRONTEND) {
      apiOverride = ServerMock.get();
    }
    this.dispatcherClient = new Client.Dispatcher(
      msg => this.dispatchMessage(msg),
      new Client.Api(new Client.Configuration(apiConf), apiOverride));
    const adminStore = ServerAdmin.get().getStore();
    this.dispatcherAdmin = new Admin.Dispatcher(
      msg => this.dispatchMessage(msg, adminStore),
      new Admin.Api(new Admin.Configuration(apiConf), apiOverride));

    if (!windowIso.isSsr) {
      var { users: { viewerUserId }, ideas: { bySearch } } = this.store.getState();
      this.store.subscribe(() => {
        const state = this.store.getState();
        if (state.users.viewerUserId === viewerUserId && state.ideas.bySearch === bySearch) return;
        // Content that was dropped has to be requested again, even if it was requested just now
        if (state.users.viewerUserId !== viewerUserId
          || Object.keys(bySearch).some(searchKey => !state.ideas.bySearch[searchKey])) {
          this.dispatchDebounceCache.clear();
        }
        viewerUserId = state.users.viewerUserId;
        bySearch = state.ideas.bySearch;
      });
    }
  }

  dispatchMessage(msg: any, storeOther?: Store<any, any>): Promise<any> {
    const state = this.store.getState();
    msg.meta = {
      ...msg.meta,
      viewerUserId: state.users.viewerUserId,
      ...getPreviousVoteMeta(state, msg.meta),
    };
    return Server._dispatch(msg, this.store, storeOther, this);
  }

  static async _dispatch(msg: any, store: Store<any, any>, storeOther?: Store<any, any>, server?: Server): Promise<any> {
    try {
      var result = await store.dispatch(msg);
      if (storeOther) await storeOther.dispatch(msg);
    } catch (response) {
      if (!isProd()) {
        console.trace('Dispatch error: ', msg, response);
      }
      if (response && response.status === 403 && msg?.meta?.suppressForbiddenError) {
        ServerAdmin.get().onForbidenAttemptRebind(server);
        throw response;
      }
      try {
        if (response && response.status === 429 && response.headers && response.headers.has && response.headers.has('x-cf-challenge')) {
          const challengeSubscriber = Object.values(challengeSubscribers)[0];
          if (!challengeSubscriber) {
            Object.values(errorSubscribers).forEach(subscriber => subscriber && subscriber('Failed to show captcha challenge', true));
            throw response;
          }
          var solution: string | undefined = await challengeSubscriber(response.headers.get('x-cf-challenge'));
          if (solution) {
            return msg.meta.retry({ 'x-cf-solution': solution });
          }
        }
        var errorMsg: string = '';
        var isUserFacing = false;
        if (response && response.json) {
          try {
            var body = await response.json();
            if (body && body.userFacingMessage) {
              errorMsg = body.userFacingMessage;
              isUserFacing = true;
            }
          } catch (err) {
          }
        }
        var action = msg && msg.meta && msg.meta.action || 'unknown action';
        if (errorMsg && isUserFacing) {
          // errorMsg already set above
        } else if (response.status && response.status === 403) {
          errorMsg = `Action not allowed`;
          isUserFacing = true;
          ServerAdmin.get().onForbidenAttemptRebind(server);
        } else if (response.status && response.status >= 100 && response.status < 300) {
          errorMsg = `${response.status} failed ${action}`;
        } else if (response.status && response.status >= 300 && response.status < 600) {
          errorMsg = `${response.status} failed ${action}`;
          isUserFacing = true;
        } else {
          errorMsg = `Connection failure processing ${action}`;
          isUserFacing = true;
        }
        Object.values(errorSubscribers).forEach(subscriber => subscriber && subscriber(errorMsg, isUserFacing));
      } catch (err) {
        console.log('Error dispatching error: ', err);
        Object.values(errorSubscribers).forEach(subscriber => subscriber && subscriber('Unknown error occurred, please try again', true));
      }
      throw response;
    }
    return result.value;
  }

  static initialState(projectId?: string, settings?: StateSettings): any {
    const state: ReduxState = {
      projectId: projectId || stateProjectIdDefault,
      settings: settings || stateSettingsDefault,
      conf: stateConfDefault,
      drafts: stateDraftsDefault,
      ideas: stateIdeasDefault,
      comments: stateCommentsDefault,
      users: stateUsersDefault,
      votes: stateVotesDefault,
      commentVotes: stateCommentVotesDefault,
      credits: stateCreditsDefault,
      notifications: stateNotificationsDefault,
      teammates: stateTeammatesDefault,
    };
    return state;
  }

  static augmentApiBasePath(basePath: string): string {
    if (windowIso.isSsr) {
      return basePath.replace('https://clearflask.com', windowIso.apiBasePath);
    } else {
      return basePath.replace('https://clearflask.com', `${windowIso.location.protocol}//${windowIso.location.host}`);
    }
  }

  getProjectId(): string {
    return this.store.getState().projectId!;
  }

  getStore(): Store<ReduxState, AllActions> {
    return this.store;
  }

  isModOrAdminLoggedIn(): boolean {
    if (ServerAdmin.get().isAdminLoggedIn()) return true;
    // Regardless of status, binding again must not close what a moderator is editing
    return !!this.store.getState().users.loggedIn.user?.isMod;
  }

  dispatch(props: DispatchProps = {}): Promise<Client.Dispatcher> {
    this.clearDebounceIfUserChanged();
    return Server.__dispatch(props, this.dispatcherClient, this.dispatchDebounceCache);
  }

  dispatchAdmin(props: DispatchProps = {}): Promise<Admin.Dispatcher> {
    this.clearDebounceIfUserChanged();
    return Server.__dispatch(props, this.dispatcherAdmin, this.dispatchDebounceCache);
  }

  /**
   * Moderator endpoints are refused on a lapsed plan or after a demotion, where the same person can still do what any
   * other user can. If userCall is set, it is then used instead.
   */
  async dispatchAdminOrUser<T>(
    adminCall: (dispatcher: Admin.Dispatcher, metaExtra?: any) => Promise<T>,
    userCall?: (dispatcher: Client.Dispatcher) => Promise<T>,
  ): Promise<T> {
    const dispatcherAdmin = await this.dispatchAdmin();
    if (!userCall) return adminCall(dispatcherAdmin);
    try {
      return await adminCall(dispatcherAdmin, { suppressForbiddenError: true });
    } catch (e) {
      if ((e as any)?.status !== 403) throw e;
    }
    return userCall(await this.dispatch());
  }

  /** Another user may get a different response to the same call */
  clearDebounceIfUserChanged() {
    const user = this.store.getState().users.loggedIn.user;
    if (user === this.dispatchDebounceUser) return;
    this.dispatchDebounceUser = user;
    this.dispatchDebounceCache.clear();
  }

  static __dispatch<D extends object>(props: DispatchProps = {}, dispatcher: D, debounceCache: Cache): Promise<D> {
    if (!props.ssr && windowIso.isSsr) {
      return new Promise(() => {
      }); // Promise that never resolves
    }
    const ssrContext = props.ssrRequestContext || getSsrRequestContext();
    var dispatchPromise = Promise.resolve(dispatcher);

    if (props.debounce || (props.ssr && windowIso.isSsr)) {
      // Proxy our dispatcher to:
      // - Await all API calls
      // - Attach handler for status passthrough
      // - Debounce API callse
      dispatchPromise = dispatchPromise.then(dispatcher => {
        return new Proxy(dispatcher, {
          get(target, prop) {
            if (typeof target[prop] === 'function') {
              return new Proxy(target[prop], {
                apply: (target, thisArg, argumentsList) => {
                  // Skip anonymous functions
                  if (target.name === '') {
                    return Reflect.apply(target, thisArg, argumentsList);
                  }
                  var result;
                  if (props.debounce && target?.name) {
                    // Debounce same calls
                    debounceCache.cleanup();
                    const key = getSearchKey({
                      fun: target.name,
                      req: argumentsList?.[0],
                    });
                    result = debounceCache.get(key);
                    if (!result) {
                      result = Reflect.apply(target, thisArg, argumentsList);
                      debounceCache.put(key, result, typeof props.debounce === 'number' ? props.debounce : 2000);
                    }
                  } else {
                    result = Reflect.apply(target, thisArg, argumentsList);
                  }
                  // SSR passthrough
                  if (!!result.catch && props.ssrStatusPassthrough && ssrContext) {
                    result = result.catch(err => {
                      if (isNaN(err?.status)) {
                        ssrContext.staticRouterContext.statusCode = 500;
                      } else {
                        ssrContext.staticRouterContext.statusCode = err.status;
                      }
                      if (prop === 'configBindSlug' && err?.status === 404) {
                        ssrContext.staticRouterContext.projectNotFound = true;
                      }
                    });
                  }
                  // SSR await promise
                  if (!!result.then && props.ssr && ssrContext) {
                    ssrContext.awaitPromises.push(result);
                  }
                  // Finally return it
                  return result;
                },
              });
            } else {
              return Reflect.get(target, prop);
            }
          },
        });
      });
    }

    // We need to await for our proxy to get called so let's
    // assert ourselves at the end of the next promise chain
    // and ensure we await it in SSR
    if (props.ssr && ssrContext) {
      // Await the Dispatcher first
      ssrContext.awaitPromises.push(dispatchPromise);
      // Await all subsequent 'then' calls
      // Note: 'then' is also called during async-await so it works there too.
      dispatchPromise.then = (function(_super) {
        return function(this: any) {
          var apiPromise = _super.apply(this, arguments as any);
          ssrContext.awaitPromises.push(apiPromise);
          return apiPromise;
        };
      })(dispatchPromise.then) as any;
    }

    return dispatchPromise;
  }

  subscribeToChanges(editor: ConfigEditor.Editor, debounceWait: number | undefined = undefined) {
    if (debounceWait === undefined) {
      editor.subscribe(() => this.overrideConfig(editor.getConfig()));
    } else {
      const overrideConfigDebounced = debounce(this.overrideConfig.bind(this), debounceWait);
      editor.subscribe(() => overrideConfigDebounced(editor.getConfig()));
    }
  }

  static _subscribeToErrors(subscriber: ((errorMsg: string, isUserFacing: boolean) => void), subscriberId: string = randomUuid()): Unsubscribe | undefined {
    if (!!errorSubscribers[subscriberId]) return;
    errorSubscribers[subscriberId] = subscriber;
    return () => delete errorSubscribers[subscriberId];
  }

  static _subscribeChallenger(subscriber: ((challenge: string) => Promise<string | undefined>)): Unsubscribe {
    const subscriberId = randomUuid();
    challengeSubscribers[subscriberId] = subscriber;
    return () => delete challengeSubscribers[subscriberId];
  }

  overrideConfig(config: Admin.ConfigAdmin): void {
    const msg: Admin.configGetAdminActionFulfilled = {
      type: Admin.configGetAdminActionStatus.Fulfilled,
      meta: {
        action: Admin.Action.configGetAdmin,
        request: {
          projectId: this.getProjectId(),
        },
      },
      payload: { config: config, version: randomUuid() },
    };
    Server._dispatch(msg, this.store);
  }
}

const onlyFulfilled = <T extends { status?: Status }>(entries: { [key: string]: T }): { [key: string]: T } => {
  const result: { [key: string]: T } = {};
  Object.keys(entries).forEach(key => {
    if (entries[key].status === Status.FULFILLED) result[key] = entries[key];
  });
  return result;
}

/** The page is rendered on the server without a user, whatever failed there may succeed in the browser */
const withoutFailedRequests = (state: ReduxState): ReduxState => ({
  ...state,
  ideas: { ...state.ideas, byId: onlyFulfilled(state.ideas.byId), bySearch: onlyFulfilled(state.ideas.bySearch) },
  comments: { ...state.comments, bySearch: onlyFulfilled(state.comments.bySearch) },
  users: { ...state.users, byId: onlyFulfilled(state.users.byId) },
});

export const getSearchKey = (search?: object): string => {
  var searchKey = 'sk';
  if (search === undefined) return searchKey;
  const keys = Object.keys(search);
  // Consistently return the same key by sorting by keys
  keys.sort();
  keys.forEach(key => {
    var val = search[key];
    if (val instanceof Date) val = val + '';
    const isArray = Array.isArray(val);
    const isObject = typeof val === 'object';
    if (val === undefined
      || (isArray && !((val as Array<any>)?.length))
      || (isObject && !Object.keys(val)?.length)) {
      return;
    }

    searchKey += ';' + key + '=' + JSON.stringify(isObject ? getSearchKey(val) : val);
  });
  return searchKey;
};

const stateProjectIdDefault = null;

function reducerProjectId(projectId: string | null = stateProjectIdDefault, action: AllActions): string | null {
  switch (action.type) {
    case Admin.configGetAdminActionStatus.Fulfilled:
      return action.payload.config.projectId || projectId;
    case Client.configBindSlugActionStatus.Fulfilled:
    case Client.configAndUserBindSlugActionStatus.Fulfilled:
      return action.payload.projectId || action.payload.config?.config.projectId || projectId;
    default:
      return projectId;
  }
}

export const cssBlurry: Record<string, string | CSSProperties> = {
  color: 'transparent',
  textShadow: '3px 0px 6px rgba(0,0,0,0.8)',
};

interface updateSettingsAction {
  type: 'updateSettings';
  payload: Partial<StateSettings>;
}

export interface StateSettings {
  suppressSetTitle?: boolean;
  forceEmbed?: boolean;
  demoSsoOauthRedirect?: boolean;
  demoUserIsInteracting?: boolean;
  demoPortalContainer?: React.RefObject<any>;
  demoFlashPostVotingControls?: boolean;
  demoFundingControlAnimate?: Array<{
    index: number;
    fundDiff: number;
  }>,
  demoFundingAnimate?: number,
  demoVotingExpressionsAnimate?: Array<{
    type: 'vote';
    upvote: boolean;
  } | {
    type: 'express';
    update: Client.IdeaVoteUpdateExpressions;
  }>,
  demoBlurryShadow?: boolean;
  demoCreateAnimate?: {
    title: string;
    description?: string;
    similarSearchTerm?: string;
  };
  demoSearchAnimate?: Array<{
    term: string;
    update: Partial<Client.IdeaSearch>;
  }>;
  demoMenuAnimate?: Array<{
    path: string;
  }>;
  demoDisableExplorerExpanded?: boolean;
  demoScrollY?: boolean;
  demoDisablePostOpen?: boolean;
};
const stateSettingsDefault = {};

function reducerSettings(state: StateSettings = stateSettingsDefault, action: AllActions): StateSettings {
  switch (action.type) {
    case 'updateSettings':
      return {
        ...state,
        ...action.payload,
      };
    default:
      return state;
  }
}

export interface StateConf {
  status?: Status;
  conf?: Client.Config;
  onboardBefore?: Client.Onboarding;
  ver?: string;
  browserPushPublicKey?: string;
  rejectionMessage?: string;
}

const stateConfDefault = {};

function reducerConf(state: StateConf = stateConfDefault, action: AllActions): StateConf {
  switch (action.type) {
    case Client.configBindSlugActionStatus.Pending:
    case Client.configAndUserBindSlugActionStatus.Pending:
      // Binding again must not take down the page or its login, with whatever was typed in it
      if (state.conf || state.onboardBefore) return state;
      return {
        status: Status.PENDING,
        rejectionMessage: undefined,
      };
    case Admin.projectCreateAdminActionStatus.Fulfilled:
    case Admin.configGetAdminActionStatus.Fulfilled:
      const versionedConfigAdmin = action.type === Admin.projectCreateAdminActionStatus.Fulfilled
        ? action.payload.config
        : action.payload;
      return {
        status: Status.FULFILLED,
        rejectionMessage: undefined,
        conf: versionedConfigAdmin.config,
        ver: versionedConfigAdmin.version,
        browserPushPublicKey: state.browserPushPublicKey,
      };
    case Client.configBindSlugActionStatus.Fulfilled:
    case Client.configAndUserBindSlugActionStatus.Fulfilled:
      return {
        status: Status.FULFILLED,
        rejectionMessage: undefined,
        conf: action.payload.config?.config,
        onboardBefore: action.payload.onboardBefore,
        ver: action.payload.config?.version,
        browserPushPublicKey: action.payload.browserPushPublicKey,
      };
    case Client.configBindSlugActionStatus.Rejected:
    case Client.configAndUserBindSlugActionStatus.Rejected:
      if (state.conf || state.onboardBefore) return state;
      return {
        status: Status.REJECTED,
        rejectionMessage: action.payload.userFacingMessage,
      };
    default:
      return state;
  }
}

interface ideaSearchResultRemoveIdeaAction {
  type: 'ideaSearchResultRemoveIdea';
  payload: {
    searchKey: string;
    ideaId: string;
  };
}

interface ideaSearchResultAddIdeaAction {
  type: 'ideaSearchResultAddIdea';
  payload: {
    searchKey: string;
    ideaId: string;
    index: number;
  };
}

export interface StateIdeas {
  byId: {
    [ideaId: string]: {
      status: Status;
      idea?: Client.Idea;
    }
  };
  // TODO eventually we should invalidate these searches over time
  bySearch: {
    [searchKey: string]: {
      status?: Status, // Unset if results are outdated
      ideaIds?: string[],
      cursor?: string,
      filterStatusIds?: string[],
      invertStatus?: boolean,
    }
  };
  maxFundAmountSeen: number;
}

type StateIdeasSearch = StateIdeas['bySearch'][string];

/** Drops searches whose results may now include a post with the given status */
const invalidateSearchesByStatus = (
  bySearch: StateIdeas['bySearch'],
  statusId: string | undefined,
  ignoreKeys?: Set<string>,
): StateIdeas['bySearch'] => {
  const canInclude = (search: StateIdeasSearch): boolean => !search.filterStatusIds?.length
    || (statusId !== undefined && search.filterStatusIds.includes(statusId)) !== !!search.invertStatus;
  const kept = Object.entries(bySearch).filter(([searchKey, search]) => !!ignoreKeys?.has?.(searchKey) || !canInclude(search));
  return kept.length === Object.keys(bySearch).length ? bySearch : Object.fromEntries(kept);
};

const removeFromSearches = (
  bySearch: StateIdeas['bySearch'],
  ideaId: string,
  ignoreKeys?: Set<string>,
): StateIdeas['bySearch'] => !Object.values(bySearch).some(search => search.ideaIds?.includes(ideaId)) ? bySearch
    : Object.fromEntries(Object.entries(bySearch).map(([searchKey, search]) => [
      searchKey,
      ignoreKeys?.has?.(searchKey) || !search.ideaIds?.includes(ideaId) ? search : {
        ...search,
        ideaIds: search.ideaIds.filter(id => id !== ideaId),
      },
    ]));

/** A page requested more than once, or requested for a list that was loaded anew in the meantime */
const isOutdatedPage = (requestCursor: string | undefined, currentCursor: string | undefined): boolean =>
  requestCursor !== undefined && requestCursor !== currentCursor;

const stateIdeasDefault = {
  byId: {},
  bySearch: {},
  maxFundAmountSeen: 0,
};

function reducerIdeas(state: StateIdeas = stateIdeasDefault, action: AllActions): StateIdeas {
  var searchKey;
  switch (action.type) {
    case Client.ideaGetActionStatus.Pending:
      return {
        ...state,
        byId: {
          ...state.byId,
          [action.meta.request.ideaId]: { status: Status.PENDING },
        },
      };
    case Client.ideaGetActionStatus.Rejected:
      return {
        ...state,
        byId: {
          ...state.byId,
          [action.meta.request.ideaId]: { status: Status.REJECTED },
        },
      };
    case Client.ideaGetActionStatus.Fulfilled:
      return {
        ...state,
        byId: {
          ...state.byId,
          [action.payload.ideaId]: {
            idea: action.payload,
            status: Status.FULFILLED,
          },
        },
        maxFundAmountSeen: Math.max(action.payload.funded || 0, state.maxFundAmountSeen),
      };
    case Admin.ideaCreateAdminActionStatus.Fulfilled:
    case Client.ideaCreateActionStatus.Fulfilled:
      return {
        ...state,
        byId: {
          ...state.byId,
          [action.payload.ideaId]: {
            idea: action.payload,
            status: Status.FULFILLED,
          },
        },
        bySearch: invalidateSearchesByStatus(state.bySearch, action.payload.statusId, action.meta[ignoreSearchKeys]),
        maxFundAmountSeen: Math.max(action.payload.funded || 0, state.maxFundAmountSeen),
      };
    case Client.ideaDeleteActionStatus.Fulfilled:
    case Admin.ideaDeleteAdminActionStatus.Fulfilled:
      const { [action.meta.request.ideaId]: removedIdea, ...byIdWithoutDeleted } = state.byId;
      return {
        ...state,
        byId: byIdWithoutDeleted,
        bySearch: removeFromSearches(state.bySearch, action.meta.request.ideaId, action.meta[ignoreSearchKeys]),
      };
    case Admin.ideaUpdateAdminActionStatus.Fulfilled:
    case Client.ideaUpdateActionStatus.Fulfilled:
      var bySearchFilteredForUpdate = new Set<string>();
      const updatedIdeaStatus = state.byId[action.meta.request.ideaId]?.idea?.statusId;
      const updatedToIdeaStatus = action.type === Admin.ideaUpdateAdminActionStatus.Fulfilled
        ? action.meta.request.ideaUpdateAdmin.statusId : undefined;
      Object.entries(state.bySearch).forEach(([searchKey, search]) => {
        if (action.meta[ignoreSearchKeys]?.has?.(searchKey)) return;
        if ((updatedIdeaStatus === undefined && !search.filterStatusIds?.length)
          || (updatedIdeaStatus !== undefined && search.filterStatusIds?.includes(updatedIdeaStatus))) {
          bySearchFilteredForUpdate.add(searchKey);
        }
        if (updatedToIdeaStatus !== undefined && updatedToIdeaStatus !== updatedIdeaStatus
          && ((updatedToIdeaStatus === undefined && !search.filterStatusIds?.length)
            || (updatedToIdeaStatus !== undefined && search.filterStatusIds?.includes(updatedToIdeaStatus)))) {
          bySearchFilteredForUpdate.add(searchKey);
        }
      });
      return {
        ...state,
        byId: {
          ...state.byId,
          [action.payload.ideaId]: {
            idea: action.payload,
            status: Status.FULFILLED,
          },
        },
        bySearch: !bySearchFilteredForUpdate.size ? state.bySearch : Object.keys(state.bySearch)
          .filter(key => !bySearchFilteredForUpdate.has(key))
          .reduce((obj, key) => ({ ...obj, [key]: state.bySearch[key] }), {}),
        maxFundAmountSeen: Math.max(action.payload.funded || 0, state.maxFundAmountSeen),
      };
    case Client.ideaMergeActionStatus.Fulfilled:
    case Admin.ideaMergeAdminActionStatus.Fulfilled:
    case Admin.ideaUnMergeAdminActionStatus.Fulfilled:
    case Admin.ideaLinkAdminActionStatus.Fulfilled:
    case Admin.ideaUnLinkAdminActionStatus.Fulfilled:
      var bySearchAfterConnect = state.bySearch;
      if (action.type === Client.ideaMergeActionStatus.Fulfilled || action.type === Admin.ideaMergeAdminActionStatus.Fulfilled) {
        // Searches do not include merged posts
        bySearchAfterConnect = removeFromSearches(state.bySearch, action.payload.idea.ideaId);
      } else if (action.type === Admin.ideaUnMergeAdminActionStatus.Fulfilled) {
        bySearchAfterConnect = invalidateSearchesByStatus(state.bySearch, action.payload.idea.statusId);
      }
      return {
        ...state,
        bySearch: bySearchAfterConnect,
        byId: {
          ...state.byId,
          [action.payload.idea.ideaId]: {
            idea: action.payload.idea,
            status: Status.FULFILLED,
          },
          [action.payload.parentIdea.ideaId]: {
            idea: action.payload.parentIdea,
            status: Status.FULFILLED,
          },
        },
        maxFundAmountSeen: Math.max(
          action.payload.idea.funded || 0,
          action.payload.parentIdea.funded || 0,
          state.maxFundAmountSeen),
      };
    case Admin.ideaVoteUpdateAdminActionStatus.Fulfilled:
      return {
        ...state,
        byId: {
          ...state.byId,
          [action.payload.idea.ideaId]: {
            idea: action.payload.idea,
            status: Status.FULFILLED,
          },
        },
        maxFundAmountSeen: Math.max(action.payload.idea.funded || 0, state.maxFundAmountSeen),
      };
    case Client.commentCreateActionStatus.Fulfilled:
    case Admin.commentCreateAdminActionStatus.Fulfilled:
      // For comment creation, update idea comment counts
      const postIdWithNewComment = action.type === Admin.commentCreateAdminActionStatus.Fulfilled
        ? (action.meta.request.commentCreateAdmin.mergedPostId || action.meta.request.ideaId)
        : (action.meta.request.commentCreate.mergedPostId || action.meta.request.ideaId);
      return !state.byId[postIdWithNewComment] ? state : {
        ...state,
        byId: {
          ...state.byId,
          [postIdWithNewComment]: {
            ...state.byId[postIdWithNewComment],
            idea: {
              ...state.byId[postIdWithNewComment].idea!,
              commentCount: (state.byId[postIdWithNewComment].idea?.commentCount || 0) + 1,
              ...(!!action.payload.parentCommentId ? {} : {
                childCommentCount: (state.byId[postIdWithNewComment].idea?.childCommentCount || 0) + 1,
              }),
            },
          },
        },
      };
    case Client.ideaGetAllActionStatus.Pending:
      return {
        ...state,
        byId: {
          ...state.byId,
          ...action.meta.request.ideaGetAll.postIds.reduce(
            (ideasById, ideaId) => {
              ideasById[ideaId] = {
                status: Status.PENDING,
              };
              return ideasById;
            }, {}),
        },
      };
    case Client.ideaGetAllActionStatus.Rejected:
      return {
        ...state,
        byId: {
          ...state.byId,
          ...action.meta.request.ideaGetAll.postIds.reduce(
            (ideasById, ideaId) => {
              ideasById[ideaId] = {
                status: Status.REJECTED,
              };
              return ideasById;
            }, {}),
        },
      };
    case Client.ideaGetAllActionStatus.Fulfilled:
      return {
        ...state,
        byId: {
          ...state.byId,
          ...(action.meta.request.ideaGetAll.postIds.length === action.payload.results.length
            ? action.payload.results.reduce(
              (ideasById, idea) => {
                ideasById[idea.ideaId] = {
                  idea: idea,
                  status: Status.FULFILLED,
                };
                return ideasById;
              }, {})
            : action.meta.request.ideaGetAll.postIds.reduce(
              (ideasById, ideaId) => {
                const idea = action.payload.results.find(idea => idea.ideaId === ideaId);
                ideasById[ideaId] = {
                  idea: idea,
                  status: !!idea ? Status.FULFILLED : Status.REJECTED,
                };
                return ideasById;
              }, {})),
        },
        maxFundAmountSeen: Math.max(
          action.payload.results.reduce((max, idea) => Math.max(max, idea.funded || 0), 0) || 0,
          state.maxFundAmountSeen),
      };
    case Client.ideaSearchActionStatus.Pending:
    case Admin.ideaSearchAdminActionStatus.Pending:
      searchKey = getSearchKey(action.type === Admin.ideaSearchAdminActionStatus.Pending
        ? action.meta.request.ideaSearchAdmin
        : action.meta.request.ideaSearch);
      return {
        ...state,
        bySearch: {
          ...state.bySearch,
          [searchKey]: {
            ...state.bySearch[searchKey],
            status: Status.PENDING,
          },
        },
      };
    case Client.ideaSearchActionStatus.Rejected:
    case Admin.ideaSearchAdminActionStatus.Rejected:
      searchKey = getSearchKey(action.type === Admin.ideaSearchAdminActionStatus.Rejected
        ? action.meta.request.ideaSearchAdmin
        : action.meta.request.ideaSearch);
      return {
        ...state,
        bySearch: {
          ...state.bySearch,
          [searchKey]: {
            ...state.bySearch[searchKey],
            status: Status.REJECTED,
          },
        },
      };
    case Client.ideaSearchActionStatus.Fulfilled:
    case Admin.ideaSearchAdminActionStatus.Fulfilled:
      searchKey = getSearchKey(action.type === Admin.ideaSearchAdminActionStatus.Fulfilled
        ? action.meta.request.ideaSearchAdmin
        : action.meta.request.ideaSearch);
      var filterStatusIds = action.type === Admin.ideaSearchAdminActionStatus.Fulfilled
        ? action.meta.request.ideaSearchAdmin.filterStatusIds
        : action.meta.request.ideaSearch.filterStatusIds;
      var invertStatus = action.type === Admin.ideaSearchAdminActionStatus.Fulfilled
        ? action.meta.request.ideaSearchAdmin.invertStatus
        : action.meta.request.ideaSearch.invertStatus;
      if (isOutdatedPage(action.meta.request.cursor, state.bySearch[searchKey]?.cursor)) return state;
      return {
        ...state,
        byId: {
          ...state.byId,
          ...(action.payload.results as Client.Idea[]).reduce<any>(
            (ideasById, idea) => {
              ideasById[idea.ideaId] = {
                idea: idea,
                status: Status.FULFILLED,
              };
              return ideasById;
            }, {}),
        },
        bySearch: {
          ...state.bySearch,
          [searchKey]: {
            status: Status.FULFILLED,
            ideaIds: (action.meta.request.cursor !== undefined && state.bySearch[searchKey] && action.meta.request.cursor === state.bySearch[searchKey].cursor)
              ? [ // Append results to existing idea ids
                ...(state.bySearch[searchKey].ideaIds || []),
                ...(action.payload.results as Client.Idea[]).map(idea => idea.ideaId),
              ] : ( // Replace results of the first page
                (action.payload.results as Client.Idea[]).map(idea => idea.ideaId)
              ),
            cursor: action.payload.cursor,
            filterStatusIds,
            invertStatus,
          },
        },
        maxFundAmountSeen: Math.max(
          (action.payload.results as Client.Idea[]).reduce((max, idea) => Math.max(max, idea.funded || 0), 0) || 0,
          state.maxFundAmountSeen),
      };
    case 'ideaSearchResultRemoveIdea':
      searchKey = action.payload.searchKey;
      return {
        ...state,
        bySearch: {
          ...state.bySearch,
          [searchKey]: {
            ...state.bySearch[searchKey],
            ideaIds: (state.bySearch[searchKey]?.ideaIds || []).filter(id => id !== action.payload.ideaId),
          },
        },
      };
    case 'ideaSearchResultAddIdea':
      searchKey = action.payload.searchKey;
      return {
        ...state,
        bySearch: {
          ...state.bySearch,
          [searchKey]: {
            ...state.bySearch[searchKey],
            ideaIds: [
              ...(state.bySearch[searchKey]?.ideaIds?.slice(0, action.payload.index) || []),
              action.payload.ideaId,
              ...(state.bySearch[searchKey]?.ideaIds?.slice(action.payload.index) || []),
            ],
          },
        },
      };
    case Client.ideaVoteUpdateActionStatus.Pending:
    case Client.ideaVoteUpdateActionStatus.Rejected:
      // All of this below fakes the vote counts before server returns a real value
      // In case of rejection, it undoes the faking
      const isPending = action.type === Client.ideaVoteUpdateActionStatus.Pending;
      const idea = state.byId[action.meta.request.ideaId];
      if (!idea || !idea.idea) return state;
      state.byId[action.meta.request.ideaId] = idea;
      const previousVote: Partial<Client.IdeaVote> = getPreviousVote(action);
      if (action.meta.request.ideaVoteUpdate.fundDiff !== undefined) {
        const fundDiff = action.meta.request.ideaVoteUpdate.fundDiff;
        if (fundDiff !== 0) {
          idea.idea.funded = (idea.idea.funded || 0) + (isPending ? fundDiff : -fundDiff);
        }
        const previousFundersCount = (previousVote.fundAmount || 0) > 0 ? 1 : 0;
        const fundersCount = (previousVote.fundAmount || 0) + fundDiff > 0 ? 1 : 0;
        const fundersCountDiff = isPending ? fundersCount - previousFundersCount : previousFundersCount - fundersCount;
        if (fundersCountDiff) {
          idea.idea.fundersCount = (idea.idea.fundersCount || 0) + fundersCountDiff;
        }
      }
      if (action.meta.request.ideaVoteUpdate.vote !== undefined) {
        const previousVoteVal = (previousVote.vote === Client.VoteOption.Upvote ? 1 : (previousVote.vote === Client.VoteOption.Downvote ? -1 : 0));
        const voteVal = (action.meta.request.ideaVoteUpdate.vote === Client.VoteOption.Upvote ? 1 : (action.meta.request.ideaVoteUpdate.vote === Client.VoteOption.Downvote ? -1 : 0));
        const voteDiff = isPending ? voteVal - previousVoteVal : previousVoteVal - voteVal;
        if (voteDiff !== 0) {
          idea.idea.voteValue = (idea.idea.voteValue || 0) + voteDiff;
        }
      }
      if (action.meta.request.ideaVoteUpdate.expressions !== undefined) {
        const expression: string | undefined = action.meta.request.ideaVoteUpdate.expressions.expression;
        var addExpressions: string[] = [];
        var removeExpressions: string[] = [];
        switch (action.meta.request.ideaVoteUpdate.expressions.action) {
          case Client.IdeaVoteUpdateExpressionsActionEnum.Set:
            if (expression && !(previousVote.expression || []).includes(expression)) {
              addExpressions.push(expression);
            }
            removeExpressions = (previousVote.expression || []).filter(e => e !== expression);
            break;
          case Client.IdeaVoteUpdateExpressionsActionEnum.Unset:
            removeExpressions = (previousVote.expression || []);
            break;
          case Client.IdeaVoteUpdateExpressionsActionEnum.Add:
            if (expression && !(previousVote.expression || []).includes(expression)) {
              addExpressions.push(expression);
            }
            break;
          case Client.IdeaVoteUpdateExpressionsActionEnum.Remove:
            if (expression && (previousVote.expression || []).includes(expression)) {
              removeExpressions.push(expression);
            }
            break;
        }
        const expressions = { ...idea.idea.expressions };
        (isPending ? addExpressions : removeExpressions).forEach(e => expressions[e] = (expressions[e] || 0) + 1);
        (isPending ? removeExpressions : addExpressions).forEach(e => {
          expressions[e] = (expressions[e] || 0) - 1;
          if (expressions[e] <= 0) delete expressions[e];
        });
        idea.idea.expressions = expressions;
      }
      return {
        ...state,
        byId: {
          ...state.byId,
          [action.meta.request.ideaId]: {
            ...state.byId[action.meta.request.ideaId],
            idea: idea.idea,
          },
        },
      };
    case Client.ideaVoteUpdateActionStatus.Fulfilled:
      return {
        ...state,
        byId: {
          ...state.byId,
          [action.payload.idea.ideaId]: {
            idea: action.payload.idea,
            status: Status.FULFILLED,
          },
        },
        maxFundAmountSeen: Math.max(action.payload.idea.funded || 0, state.maxFundAmountSeen),
      };
    case Client.userBindActionStatus.Fulfilled:
    case Client.userBindSlugActionStatus.Fulfilled:
    case Client.configAndUserBindSlugActionStatus.Fulfilled:
    case Client.userLoginActionStatus.Fulfilled:
    case Client.userCreateActionStatus.Fulfilled:
      const signedInUser: Client.UserMe | undefined = action.type === Client.userLoginActionStatus.Fulfilled
        ? action.payload : action.payload.user;
      if (!signedInUser) return state;
      // The user may see posts that were not found before, only moderators also see more posts in lists
      return {
        ...state,
        byId: onlyFulfilled(state.byId),
        bySearch: !signedInUser.isMod ? onlyFulfilled(state.bySearch) : Object.keys(state.bySearch)
          .reduce((obj, key) => ({ ...obj, [key]: { ...state.bySearch[key], status: undefined, cursor: undefined } }), {}),
      };
    default:
      return state;
  }
}

interface draftSearchResultAddDraftAction {
  type: 'draftSearchResultAddDraft';
  payload: {
    searchKey: string;
    draftId: string;
  };
}

export interface StateDrafts {
  byId: {
    [draftId: string]: {
      status: Status;
      draft?: Admin.IdeaDraftAdmin;
    }
  };
  // TODO eventually we should invalidate these searches over time
  bySearch: {
    [searchKey: string]: {
      status: Status,
      draftIds?: string[],
      cursor?: string,
    }
  };
}

const stateDraftsDefault = {
  byId: {},
  bySearch: {},
};

function reducerDrafts(state: StateDrafts = stateDraftsDefault, action: AllActions): StateDrafts {
  var searchKey;
  switch (action.type) {
    case 'draftSearchResultAddDraft':
      searchKey = action.payload.searchKey;
      return {
        ...state,
        bySearch: {
          ...state.bySearch,
          [searchKey]: {
            ...state.bySearch[searchKey],
            draftIds: [
              action.payload.draftId,
              ...(state.bySearch[searchKey]?.draftIds || []),
            ],
          },
        },
      };
    case Admin.ideaDraftCreateAdminActionStatus.Fulfilled:
      return {
        ...state,
        byId: {
          ...state.byId,
          [action.payload.draftId]: {
            draft: action.payload,
            status: Status.FULFILLED,
          },
        },
      };
    case Admin.ideaDraftDeleteAdminActionStatus.Fulfilled:
    case Admin.ideaCreateAdminActionStatus.Fulfilled:
      const draftIdToDelete = action.type === Admin.ideaDraftDeleteAdminActionStatus.Fulfilled
        ? action.meta.request.draftId
        : action.meta.request.deleteDraftId;
      if (!draftIdToDelete) return state;
      const { [draftIdToDelete]: removedDraft, ...byIdWithoutDeleted } = state.byId;
      return {
        ...state,
        byId: byIdWithoutDeleted,
      };
    case Admin.ideaDraftGetAdminActionStatus.Pending:
    case Admin.ideaDraftUpdateAdminActionStatus.Pending:
      return {
        ...state,
        byId: {
          ...state.byId,
          [action.meta.request.draftId]: {
            ...state.byId[action.meta.request.draftId],
            status: Status.PENDING,
          },
        },
      };
    case Admin.ideaDraftGetAdminActionStatus.Rejected:
    case Admin.ideaDraftUpdateAdminActionStatus.Rejected:
      return {
        ...state,
        byId: {
          ...state.byId,
          [action.meta.request.draftId]: {
            ...state.byId[action.meta.request.draftId],
            status: Status.REJECTED,
          },
        },
      };
    case Admin.ideaDraftGetAdminActionStatus.Fulfilled:
    case Admin.ideaDraftUpdateAdminActionStatus.Fulfilled:
      const draft = action.type === Admin.ideaDraftUpdateAdminActionStatus.Fulfilled
        ? action.meta.request.ideaCreateAdmin
        : action.payload;
      return {
        ...state,
        byId: {
          ...state.byId,
          [action.meta.request.draftId]: {
            draft: {
              lastSaved: new Date(),
              ...draft,
              draftId: action.meta.request.draftId,
            },
            status: Status.FULFILLED,
          },
        },
      };
    case Admin.ideaDraftSearchAdminActionStatus.Pending:
      searchKey = getSearchKey(action.meta.request.ideaDraftSearch);
      return {
        ...state,
        bySearch: {
          ...state.bySearch,
          [searchKey]: {
            ...state.bySearch[searchKey],
            status: Status.PENDING,
          },
        },
      };
    case Admin.ideaDraftSearchAdminActionStatus.Rejected:
      searchKey = getSearchKey(action.meta.request.ideaDraftSearch);
      return {
        ...state,
        bySearch: {
          ...state.bySearch,
          [searchKey]: {
            ...state.bySearch[searchKey],
            status: Status.REJECTED,
          },
        },
      };
    case Admin.ideaDraftSearchAdminActionStatus.Fulfilled:
      searchKey = getSearchKey(action.meta.request.ideaDraftSearch);
      if (isOutdatedPage(action.meta.request.cursor, state.bySearch[searchKey]?.cursor)) return state;
      return {
        ...state,
        byId: {
          ...state.byId,
          ...action.payload.results.reduce<any>(
            (draftsById, draft) => {
              draftsById[draft.draftId] = {
                draft,
                status: Status.FULFILLED,
              };
              return draftsById;
            }, {}),
        },
        bySearch: {
          ...state.bySearch,
          [searchKey]: {
            status: Status.FULFILLED,
            draftIds: (action.meta.request.cursor !== undefined && state.bySearch[searchKey] && action.meta.request.cursor === state.bySearch[searchKey].cursor)
              ? [ // Append results to existing draft ids
                ...(state.bySearch[searchKey].draftIds || []),
                ...action.payload.results.map(idea => idea.draftId),
              ] : ( // Replace results of the first page
                action.payload.results.map(draft => draft.draftId)
              ),
            cursor: action.payload.cursor,
          },
        },
      };
    default:
      return state;
  }
}

export interface StateComments {
  byId: {
    [commentId: string]: {
      status: Status;
      comment?: Client.Comment;
    }
  };
  byIdeaIdOrParentCommentId: {
    [ideaIdOrParentCommentId: string]: {
      status: Status;
      commentIds?: Set<string>;
    }
  };
  bySearch: {
    [searchKey: string]: {
      status: Status,
      commentIds?: string[],
      cursor?: string,
    }
  };
  bySearchAdmin: {
    [searchKey: string]: {
      status: Status,
      commentIds?: string[],
      cursor?: string,
    }
  };
}

const stateCommentsDefault = {
  byId: {},
  byIdeaIdOrParentCommentId: {},
  bySearch: {},
  bySearchAdmin: {},
};

function reducerComments(state: StateComments = stateCommentsDefault, action: AllActions): StateComments {
  var searchKey;
  switch (action.type) {
    case Client.ideaCommentSearchActionStatus.Pending:
      return {
        ...state,
        byIdeaIdOrParentCommentId: {
          ...state.byIdeaIdOrParentCommentId,
          [action.meta.request.ideaCommentSearch.parentCommentId || action.meta.request.ideaId]: {
            ...state.byIdeaIdOrParentCommentId[action.meta.request.ideaCommentSearch.parentCommentId || action.meta.request.ideaId],
            status: Status.PENDING,
          },
        },
      };
    case Client.ideaCommentSearchActionStatus.Rejected:
      return {
        ...state,
        byIdeaIdOrParentCommentId: {
          ...state.byIdeaIdOrParentCommentId,
          [action.meta.request.ideaCommentSearch.parentCommentId || action.meta.request.ideaId]: {
            ...state.byIdeaIdOrParentCommentId[action.meta.request.ideaCommentSearch.parentCommentId || action.meta.request.ideaId],
            status: Status.REJECTED,
          },
        },
      };
    case Client.commentDeleteActionStatus.Fulfilled:
    case Admin.commentDeleteAdminActionStatus.Fulfilled:
    case Client.commentUpdateActionStatus.Fulfilled:
    case Client.commentVoteUpdateActionStatus.Fulfilled:
      const comment = action.type === Client.commentVoteUpdateActionStatus.Fulfilled
        ? action.payload.comment : action.payload;
      return {
        ...state,
        byId: {
          ...state.byId,
          [action.meta.request.commentId]: {
            status: Status.FULFILLED,
            comment,
          },
        },
      };
    case Client.ideaCommentSearchActionStatus.Fulfilled:
      // First set state
      var newState = {
        ...state,
        byIdeaIdOrParentCommentId: {
          ...state.byIdeaIdOrParentCommentId,
          [action.meta.request.ideaCommentSearch.parentCommentId || action.meta.request.ideaId]: {
            ...state.byIdeaIdOrParentCommentId[action.meta.request.ideaCommentSearch.parentCommentId || action.meta.request.ideaId],
            status: Status.FULFILLED,
          },
        },
      };
      // Then put all the comments in the right places
      action.payload.results.forEach(comment => newState.byIdeaIdOrParentCommentId = {
        ...newState.byIdeaIdOrParentCommentId,
        [comment.parentCommentId || action.meta.request.ideaId]: {
          ...newState.byIdeaIdOrParentCommentId[comment.parentCommentId || action.meta.request.ideaId],
          status: Status.FULFILLED,
          commentIds: new Set([
            ...(newState.byIdeaIdOrParentCommentId[comment.parentCommentId || action.meta.request.ideaId]?.commentIds || []),
            comment.commentId,
          ]),
        },
      });
      return {
        ...newState,
        byIdeaIdOrParentCommentId: newState.byIdeaIdOrParentCommentId,
        byId: {
          ...newState.byId,
          ...action.payload.results.reduce(
            (commentsById, comment) => {
              commentsById[comment.commentId] = {
                comment: {
                  ...comment,
                },
                status: Status.FULFILLED,
              };
              return commentsById;
            }, {}),
        },
      };
    case Client.commentCreateActionStatus.Fulfilled:
    case Admin.commentCreateAdminActionStatus.Fulfilled:
      const parentCommentOrMergedPostId = action.type === Admin.commentCreateAdminActionStatus.Fulfilled
        ? (action.payload.parentCommentId || action.meta.request.commentCreateAdmin.mergedPostId)
        : (action.payload.parentCommentId || action.meta.request.commentCreate.mergedPostId);
      return {
        ...state,
        byIdeaIdOrParentCommentId: {
          ...state.byIdeaIdOrParentCommentId,
          [action.payload.parentCommentId || action.payload.ideaId]: {
            ...state.byIdeaIdOrParentCommentId[action.payload.parentCommentId || action.payload.ideaId],
            status: Status.FULFILLED,
            commentIds: new Set([
              ...(state.byIdeaIdOrParentCommentId[action.payload.parentCommentId || action.payload.ideaId] && state.byIdeaIdOrParentCommentId[action.payload.parentCommentId || action.payload.ideaId].commentIds || []),
              action.payload.commentId,
            ]),
          },
        },
        byId: {
          ...state.byId,
          [action.payload.commentId]: {
            comment: {
              ...action.payload,
              // If this is a comment directly underneath a merged post, the parentCommentId needs to be set
              parentCommentId: parentCommentOrMergedPostId,
            },
            status: Status.FULFILLED,
          },
          // Also increase the child comment count on the parent comment
          ...((!!parentCommentOrMergedPostId && !!state.byId[parentCommentOrMergedPostId])
            ? {
              [parentCommentOrMergedPostId]: {
                ...state.byId[parentCommentOrMergedPostId],
                status: Status.FULFILLED,
                comment: {
                  ...state.byId[parentCommentOrMergedPostId].comment as any,
                  childCommentCount: (state.byId[parentCommentOrMergedPostId].comment?.childCommentCount || 0) + 1,
                },
              },
            }
            : {}),
        },
      };
    case Client.commentSearchActionStatus.Pending:
      searchKey = getSearchKey(action.meta.request.commentSearch);
      return {
        ...state,
        bySearch: {
          ...state.bySearch,
          [searchKey]: {
            ...state.bySearch[searchKey],
            status: Status.PENDING,
          },
        },
      };
    case Client.commentSearchActionStatus.Rejected:
      searchKey = getSearchKey(action.meta.request.commentSearch);
      return {
        ...state,
        bySearch: {
          ...state.bySearch,
          [searchKey]: {
            ...state.bySearch[searchKey],
            status: Status.REJECTED,
          },
        },
      };
    case Client.commentSearchActionStatus.Fulfilled:
      searchKey = getSearchKey(action.meta.request.commentSearch);
      if (isOutdatedPage(action.meta.request.cursor, state.bySearch[searchKey]?.cursor)) return state;
      return {
        ...state,
        byId: {
          ...state.byId,
          ...action.payload.results.reduce(
            (commentsById, comment) => {
              commentsById[comment.commentId] = {
                comment,
                status: Status.FULFILLED,
              };
              return commentsById;
            }, {}),
        },
        bySearch: {
          ...state.bySearch,
          [searchKey]: {
            status: Status.FULFILLED,
            commentIds: (action.meta.request.cursor !== undefined && state.bySearch[searchKey] && action.meta.request.cursor === state.bySearch[searchKey].cursor)
              ? [ // Append results to existing comment ids
                ...(state.bySearch[searchKey].commentIds || []),
                ...action.payload.results.map(comment => comment.commentId),
              ] : ( // Replace results of the first page
                action.payload.results.map(comment => comment.commentId)
              ),
            cursor: action.payload.cursor,
          },
        },
      };
    case Admin.commentSearchAdminActionStatus.Pending:
      searchKey = getSearchKey(action.meta.request.commentSearchAdmin);
      return {
        ...state,
        bySearchAdmin: {
          ...state.bySearchAdmin,
          [searchKey]: {
            ...state.bySearchAdmin[searchKey],
            status: Status.PENDING,
          },
        },
      };
    case Admin.commentSearchAdminActionStatus.Rejected:
      searchKey = getSearchKey(action.meta.request.commentSearchAdmin);
      return {
        ...state,
        bySearchAdmin: {
          ...state.bySearchAdmin,
          [searchKey]: {
            ...state.bySearchAdmin[searchKey],
            status: Status.REJECTED,
          },
        },
      };
    case Admin.commentSearchAdminActionStatus.Fulfilled:
      searchKey = getSearchKey(action.meta.request.commentSearchAdmin);
      if (isOutdatedPage(action.meta.request.cursor, state.bySearchAdmin[searchKey]?.cursor)) return state;
      return {
        ...state,
        byId: {
          ...state.byId,
          ...action.payload.results.reduce(
            (commentsById, comment) => {
              commentsById[comment.commentId] = {
                comment,
                status: Status.FULFILLED,
              };
              return commentsById;
            }, {}),
        },
        bySearchAdmin: {
          ...state.bySearchAdmin,
          [searchKey]: {
            status: Status.FULFILLED,
            commentIds: (action.meta.request.cursor !== undefined && state.bySearchAdmin[searchKey] && action.meta.request.cursor === state.bySearchAdmin[searchKey].cursor)
              ? [ // Append results to existing comment ids
                ...(state.bySearchAdmin[searchKey].commentIds || []),
                ...action.payload.results.map(comment => comment.commentId),
              ] : ( // Replace results of the first page
                action.payload.results.map(comment => comment.commentId)
              ),
            cursor: action.payload.cursor,
          },
        },
      };
    case Admin.ideaUnMergeAdminActionStatus.Fulfilled:
      const {
        [action.meta.request.ideaId]: removedMergedPostAsComment,
        ...byIdWithoutMergedPostAsComment
      } = state.byId;
      if (!removedMergedPostAsComment) return state;
      return {
        ...state,
        byId: byIdWithoutMergedPostAsComment,
      };
    default:
      return state;
  }
}

export interface StateUsers {
  byId: {
    [userId: string]: {
      status: Status;
      user?: Client.User | Admin.UserAdmin;
    }
  };
  // TODO eventually we should invalidate these searches over time
  bySearch: {
    [searchKey: string]: {
      status: Status,
      userIds?: string[],
      cursor?: string,
    }
  };
  loggedIn: {
    status?: Status;
    user?: Client.UserMe,
  };
  /** User the content in this store was loaded for. Unlike loggedIn, it is kept if the session ends without signing out. */
  viewerUserId?: string;
}

const stateUsersDefault = {
  byId: {},
  bySearch: {},
  loggedIn: {},
};

function reducerUsers(state: StateUsers = stateUsersDefault, action: AllActions): StateUsers {
  var searchKey;
  switch (action.type) {
    case Admin.userSearchAdminActionStatus.Pending:
      searchKey = getSearchKey(action.meta.request.userSearchAdmin);
      return {
        ...state,
        bySearch: {
          ...state.bySearch,
          [searchKey]: {
            ...state.bySearch[searchKey],
            status: Status.PENDING,
          },
        },
      };
    case Admin.userSearchAdminActionStatus.Rejected:
      searchKey = getSearchKey(action.meta.request.userSearchAdmin);
      return {
        ...state,
        bySearch: {
          ...state.bySearch,
          [searchKey]: {
            ...state.bySearch[searchKey],
            status: Status.REJECTED,
          },
        },
      };
    case Admin.userSearchAdminActionStatus.Fulfilled:
      searchKey = getSearchKey(action.meta.request.userSearchAdmin);
      if (isOutdatedPage(action.meta.request.cursor, state.bySearch[searchKey]?.cursor)) return state;
      return {
        ...state,
        byId: {
          ...state.byId,
          ...action.payload.results.reduce(
            (usersById, user) => {
              usersById[user.userId] = {
                user,
                status: Status.FULFILLED,
              };
              return usersById;
            }, {}),
        },
        bySearch: {
          ...state.bySearch,
          [searchKey]: {
            status: Status.FULFILLED,
            userIds: (action.meta.request.cursor !== undefined && state.bySearch[searchKey] && action.meta.request.cursor === state.bySearch[searchKey].cursor)
              ? [ // Append results to existing user ids
                ...(state.bySearch[searchKey].userIds || []),
                ...(action.payload.results.map(user => user.userId)),
              ] : ( // Replace results of the first page
                action.payload.results.map(user => user.userId)
              ),
            cursor: action.payload.cursor,
          },
        },
      };
    case Admin.ideaVotersGetAdminActionStatus.Fulfilled:
      return {
        ...state,
        byId: {
          ...state.byId,
          ...action.payload.results.reduce(
            (usersById, user) => {
              usersById[user.userId] = {
                user,
                status: Status.FULFILLED,
              };
              return usersById;
            }, {}),
        },
      };
    case Admin.userUpdateAdminActionStatus.Pending:
    case Client.userGetActionStatus.Pending:
    case Admin.userGetAdminActionStatus.Pending:
      return {
        ...state,
        byId: {
          ...state.byId,
          [action.meta.request.userId]: {
            ...state.byId[action.meta.request.userId],
            status: Status.PENDING,
          },
        },
      };
    case Admin.userUpdateAdminActionStatus.Rejected:
      return {
        ...state,
        byId: {
          ...state.byId,
          [action.meta.request.userId]: {
            ...state.byId[action.meta.request.userId],
            status: Status.REJECTED,
          },
        },
      };
    case Client.userGetActionStatus.Rejected:
    case Admin.userGetAdminActionStatus.Rejected:
      return {
        ...state,
        byId: {
          ...state.byId,
          [action.meta.request.userId]: {
            status: Status.REJECTED,
          },
        },
      };
    case Admin.userUpdateAdminActionStatus.Fulfilled:
    case Client.userGetActionStatus.Fulfilled:
    case Admin.userGetAdminActionStatus.Fulfilled:
      return {
        ...state,
        byId: {
          ...state.byId,
          [action.meta.request.userId]: {
            user: action.payload,
            status: Status.FULFILLED,
          },
        },
        ...(state.loggedIn.user?.userId === action.payload.userId ? {
          loggedIn: {
            ...state.loggedIn,
            user: {
              ...state.loggedIn.user,
              ...action.payload,
            },
          },
        } : {}),
      };
    case Admin.userCreateAdminActionStatus.Fulfilled:
      return {
        ...state,
        byId: {
          ...state.byId,
          [action.payload.userId]: {
            user: action.payload,
            status: Status.FULFILLED,
          },
        },
        bySearch: {},
      };
    case Client.userBindActionStatus.Pending:
    case Client.userBindSlugActionStatus.Pending:
    case Client.configAndUserBindSlugActionStatus.Pending:
      return {
        ...state,
        loggedIn: {
          ...state.loggedIn,
          status: Status.PENDING,
        },
      };
    case Client.userBindActionStatus.Rejected:
    case Client.userBindSlugActionStatus.Rejected:
    case Client.configAndUserBindSlugActionStatus.Rejected:
      return {
        ...state,
        // Only an answer without a user means that the session ended
        loggedIn: state.loggedIn.user ? {
          ...state.loggedIn,
          status: Status.FULFILLED,
        } : {
          status: Status.REJECTED,
        },
      };
    case Client.userBindActionStatus.Fulfilled:
    case Client.userBindSlugActionStatus.Fulfilled:
    case Client.configAndUserBindSlugActionStatus.Fulfilled:
      if (!action.payload.user) {
        return {
          ...state,
          loggedIn: {
            status: Status.FULFILLED,
          },
        };
      }
      return {
        ...state,
        byId: {
          ...state.byId,
          [action.payload.user.userId]: {
            user: action.payload.user,
            status: Status.FULFILLED,
          },
        },
        loggedIn: {
          user: action.payload.user,
          status: Status.FULFILLED,
        },
        viewerUserId: action.payload.user.userId,
      };
    case Client.userCreateActionStatus.Fulfilled:
    case Client.userLoginActionStatus.Fulfilled:
    case Client.userUpdateActionStatus.Fulfilled:
    case Client.categorySubscribeActionStatus.Fulfilled:
      const user = action.type === Client.userCreateActionStatus.Fulfilled
        ? action.payload.user : action.payload;
      if (user === undefined) return state;
      return {
        ...state,
        byId: {
          ...state.byId,
          [user.userId]: {
            user,
            status: Status.FULFILLED,
          },
        },
        loggedIn: {
          user,
          status: Status.FULFILLED,
        },
        viewerUserId: user.userId,
      };
    case Admin.userDeleteAdminActionStatus.Fulfilled:
      const { [action.meta.request.userId]: removedUser, ...byIdWithoutDeleted } = state.byId;
      return {
        ...state,
        byId: byIdWithoutDeleted,
      };
    case Client.userLogoutActionStatus.Fulfilled:
    case Client.userDeleteActionStatus.Fulfilled:
      if (!state.loggedIn.user) return state;
      const { [state.loggedIn.user.userId]: loggedOutUser, ...byIdWithoutLoggedOut } = state.byId;
      return {
        ...state,
        byId: byIdWithoutLoggedOut,
        loggedIn: {},
        viewerUserId: undefined,
      };
    default:
      return state;
  }
}

/** Votes are shown before the server accepts them, which needs to be undone if it does not */
const getPreviousVoteMeta = (state: ReduxState, meta?: any): { previousVote?: Partial<Client.IdeaVote> } => {
  switch (meta?.action) {
    case Client.Action.ideaVoteUpdate:
      const ideaId = meta.request.ideaId;
      return {
        previousVote: {
          vote: state.votes.votesByIdeaId[ideaId],
          expression: state.votes.expressionByIdeaId[ideaId],
          fundAmount: state.votes.fundAmountByIdeaId[ideaId],
        },
      };
    case Client.Action.commentVoteUpdate:
      return { previousVote: { vote: state.commentVotes.votesByCommentId[meta.request.commentId] } };
    default:
      return {};
  }
};
const getPreviousVote = (action: { meta: any }): Partial<Client.IdeaVote> => action.meta.previousVote || {};

export interface StateVotes {
  statusByIdeaId: { [ideaId: string]: Status };
  votesByIdeaId: { [ideaId: string]: Client.VoteOption };
  votersSearchByIdeaId: {
    [ideaId: string]: {
      status?: Status;
      voters?: Admin.UserAdmin[];
      cursor?: string;
    }
  };
  expressionByIdeaId: { [ideaId: string]: Array<string> };
  fundAmountByIdeaId: { [ideaId: string]: number };
}

const stateVotesDefault = {
  statusByIdeaId: {},
  votesByIdeaId: {},
  votersSearchByIdeaId: {},
  expressionByIdeaId: {},
  fundAmountByIdeaId: {},
};

function reducerVotes(state: StateVotes = stateVotesDefault, action: AllActions): StateVotes {
  switch (action.type) {
    case Client.ideaVoteGetOwnActionStatus.Pending:
      return {
        ...state,
        statusByIdeaId: {
          ...state.statusByIdeaId,
          ...action.meta.request.ideaIds.reduce(
            (byIdeaId, ideaId) => {
              byIdeaId[ideaId] = Status.PENDING;
              return byIdeaId;
            }, {}),
        },
      };
    case Client.ideaVoteGetOwnActionStatus.Rejected:
      return {
        ...state,
        statusByIdeaId: {
          ...state.statusByIdeaId,
          ...action.meta.request.ideaIds.reduce(
            (byIdeaId, ideaId) => {
              byIdeaId[ideaId] = Status.REJECTED;
              return byIdeaId;
            }, {}),
        },
      };
    case Client.ideaVoteGetOwnActionStatus.Fulfilled:
      return {
        ...state,
        statusByIdeaId: {
          ...state.statusByIdeaId,
          ...action.meta.request.ideaIds.reduce(
            (byIdeaId, ideaId) => {
              byIdeaId[ideaId] = Status.FULFILLED;
              return byIdeaId;
            }, {}),
        },
        votesByIdeaId: {
          ...state.votesByIdeaId,
          ...action.payload.votesByIdeaId,
        },
        expressionByIdeaId: {
          ...state.expressionByIdeaId,
          ...action.payload.expressionByIdeaId,
        },
        fundAmountByIdeaId: {
          ...state.fundAmountByIdeaId,
          ...action.payload.fundAmountByIdeaId,
        },
      };
    case Client.ideaVoteUpdateActionStatus.Pending:
      return {
        ...state,
        statusByIdeaId: {
          ...state.statusByIdeaId,
          [action.meta.request.ideaId]: Status.PENDING,
        },
        ...(action.meta.request.ideaVoteUpdate.vote ? {
          votesByIdeaId: {
            ...state.votesByIdeaId,
            [action.meta.request.ideaId]: action.meta.request.ideaVoteUpdate.vote,
          },
        } : {}),
        ...(action.meta.request.ideaVoteUpdate.expressions ? {
          expressionByIdeaId: {
            ...state.expressionByIdeaId,
            [action.meta.request.ideaId]:
            action.meta.request.ideaVoteUpdate.expressions.action === Client.IdeaVoteUpdateExpressionsActionEnum.Set
            && [action.meta.request.ideaVoteUpdate.expressions.expression!]
            || action.meta.request.ideaVoteUpdate.expressions.action === Client.IdeaVoteUpdateExpressionsActionEnum.Unset
            && []
            || action.meta.request.ideaVoteUpdate.expressions.action === Client.IdeaVoteUpdateExpressionsActionEnum.Add
            && [...new Set<string>([
              action.meta.request.ideaVoteUpdate.expressions.expression!,
              ...(state.expressionByIdeaId[action.meta.request.ideaId] || [])])]
            || action.meta.request.ideaVoteUpdate.expressions.action === Client.IdeaVoteUpdateExpressionsActionEnum.Remove
            && (state.expressionByIdeaId[action.meta.request.ideaId] || []).filter(e => e !== action.meta.request.ideaVoteUpdate.expressions!.expression)
            || [],
          },
        } : {}),
        ...(action.meta.request.ideaVoteUpdate.fundDiff ? {
          fundAmountByIdeaId: {
            ...state.fundAmountByIdeaId,
            [action.meta.request.ideaId]: (state.fundAmountByIdeaId[action.meta.request.ideaId] || 0) + action.meta.request.ideaVoteUpdate.fundDiff,
          },
        } : {}),
      };
    case Client.ideaVoteUpdateActionStatus.Rejected:
      return {
        ...state,
        statusByIdeaId: {
          ...state.statusByIdeaId,
          [action.meta.request.ideaId]: Status.REJECTED,
        },
        ...(action.meta.request.ideaVoteUpdate.vote ? {
          votesByIdeaId: {
            ...state.votesByIdeaId,
            [action.meta.request.ideaId]: getPreviousVote(action).vote || Client.VoteOption.None,
          },
        } : {}),
        ...(action.meta.request.ideaVoteUpdate.expressions ? {
          expressionByIdeaId: {
            ...state.expressionByIdeaId,
            [action.meta.request.ideaId]: getPreviousVote(action).expression || [],
          },
        } : {}),
        ...(action.meta.request.ideaVoteUpdate.fundDiff ? {
          fundAmountByIdeaId: {
            ...state.fundAmountByIdeaId,
            [action.meta.request.ideaId]: (state.fundAmountByIdeaId[action.meta.request.ideaId] || 0) - action.meta.request.ideaVoteUpdate.fundDiff,
          },
        } : {}),
      };
    case Client.ideaVoteUpdateActionStatus.Fulfilled:
    case Client.ideaGetActionStatus.Fulfilled:
    case Client.ideaCreateActionStatus.Fulfilled:
    case Admin.ideaCreateAdminActionStatus.Fulfilled:
      const ideaId = action.type === Client.ideaVoteUpdateActionStatus.Fulfilled
        ? action.meta.request.ideaId : action.payload.ideaId;
      return {
        ...state,
        statusByIdeaId: {
          ...state.statusByIdeaId,
          [ideaId]: Status.FULFILLED,
        },
        ...(action.payload.vote.vote ? {
          votesByIdeaId: {
            ...state.votesByIdeaId,
            [ideaId]: action.payload.vote.vote,
          },
        } : {}),
        ...(action.payload.vote.expression ? {
          expressionByIdeaId: {
            ...state.expressionByIdeaId,
            [ideaId]: action.payload.vote.expression,
          },
        } : {}),
        ...(action.payload.vote.fundAmount ? {
          fundAmountByIdeaId: {
            ...state.fundAmountByIdeaId,
            [ideaId]: action.payload.vote.fundAmount,
          },
        } : {}),
      };
    case Client.ideaSearchActionStatus.Fulfilled:
    case Client.ideaGetAllActionStatus.Fulfilled:
      return {
        ...state,
        statusByIdeaId: {
          ...state.statusByIdeaId,
          ...action.payload.results.reduce(
            (byIdeaId, idea) => {
              byIdeaId[idea.ideaId] = Status.FULFILLED;
              return byIdeaId;
            }, {}),
        },
        votesByIdeaId: {
          ...state.votesByIdeaId,
          ...action.payload.results.reduce(
            (votesByIdeaId, idea) => {
              if (idea.vote.vote) votesByIdeaId[idea.ideaId] = idea.vote.vote;
              return votesByIdeaId;
            }, {}),
        },
        expressionByIdeaId: {
          ...state.expressionByIdeaId,
          ...action.payload.results.reduce(
            (expressionByIdeaId, idea) => {
              if (idea.vote.expression) expressionByIdeaId[idea.ideaId] = idea.vote.expression;
              return expressionByIdeaId;
            }, {}),
        },
        fundAmountByIdeaId: {
          ...state.fundAmountByIdeaId,
          ...action.payload.results.reduce(
            (fundAmountByIdeaId, idea) => {
              if (idea.vote.fundAmount) fundAmountByIdeaId[idea.ideaId] = idea.vote.fundAmount;
              return fundAmountByIdeaId;
            }, {}),
        },
      };
    case Admin.ideaVotersGetAdminActionStatus.Pending:
      return {
        ...state,
        votersSearchByIdeaId: {
          ...state.votersSearchByIdeaId,
          [action.meta.request.ideaId]: {
            ...state.votersSearchByIdeaId[action.meta.request.ideaId],
            status: Status.PENDING,
          },
        },
      };
    case Admin.ideaVotersGetAdminActionStatus.Rejected:
      return {
        ...state,
        votersSearchByIdeaId: {
          ...state.votersSearchByIdeaId,
          [action.meta.request.ideaId]: {
            ...state.votersSearchByIdeaId[action.meta.request.ideaId],
            status: Status.REJECTED,
          },
        },
      };
    case Admin.ideaVotersGetAdminActionStatus.Fulfilled:
      if (isOutdatedPage(action.meta.request.cursor, state.votersSearchByIdeaId[action.meta.request.ideaId]?.cursor)) return state;
      return {
        ...state,
        votersSearchByIdeaId: {
          ...state.votersSearchByIdeaId,
          [action.meta.request.ideaId]: {
            ...state.votersSearchByIdeaId[action.meta.request.ideaId],
            status: Status.FULFILLED,
            voters: (action.meta.request.cursor !== undefined && action.meta.request.cursor === state.votersSearchByIdeaId[action.meta.request.ideaId]?.cursor)
              ? [ // Append results
                ...(state.votersSearchByIdeaId[action.meta.request.ideaId]?.voters || []),
                ...action.payload.results,
              ] : ( // Replace results
                action.payload.results
              ),
            cursor: action.payload.cursor,
          },
        },
      };
    case Client.userBindActionStatus.Fulfilled:
    case Client.userBindSlugActionStatus.Fulfilled:
    case Client.configAndUserBindSlugActionStatus.Fulfilled:
      // An anonymous server render marks everything as loaded without any vote
      return action.payload.user ? stateVotesDefault : state;
    case Client.userLoginActionStatus.Fulfilled:
    case Client.userCreateActionStatus.Fulfilled:
    case Client.userLogoutActionStatus.Fulfilled:
    case Client.userDeleteActionStatus.Fulfilled:
      return { // Clear on login/logout
        statusByIdeaId: {},
        votesByIdeaId: {},
        votersSearchByIdeaId: {},
        expressionByIdeaId: {},
        fundAmountByIdeaId: {},
      };
    default:
      return state;
  }
}

export interface StateCommentVotes {
  statusByCommentId: { [commentId: string]: Status };
  votesByCommentId: { [commentId: string]: Client.VoteOption };
}

const stateCommentVotesDefault = {
  statusByCommentId: {},
  votesByCommentId: {},
};

function reducerCommentVotes(state: StateCommentVotes = stateCommentVotesDefault, action: AllActions): StateCommentVotes {
  switch (action.type) {
    case Client.commentVoteGetOwnActionStatus.Pending:
      return {
        ...state,
        statusByCommentId: {
          ...state.statusByCommentId,
          ...action.meta.request.commentIds.reduce(
            (byCommentId, commentId) => {
              byCommentId[commentId] = Status.PENDING;
              return byCommentId;
            }, {}),
        },
      };
    case Client.commentVoteGetOwnActionStatus.Rejected:
      return {
        ...state,
        statusByCommentId: {
          ...state.statusByCommentId,
          ...action.meta.request.commentIds.reduce(
            (byCommentId, commentId) => {
              byCommentId[commentId] = Status.REJECTED;
              return byCommentId;
            }, {}),
        },
      };
    case Client.commentVoteGetOwnActionStatus.Fulfilled:
      return {
        ...state,
        statusByCommentId: {
          ...state.statusByCommentId,
          ...action.meta.request.commentIds.reduce(
            (byCommentId, commentId) => {
              byCommentId[commentId] = Status.FULFILLED;
              return byCommentId;
            }, {}),
        },
        votesByCommentId: {
          ...state.votesByCommentId,
          ...action.payload.votesByCommentId,
        },
      };
    case Client.commentVoteUpdateActionStatus.Pending:
      return {
        ...state,
        statusByCommentId: {
          ...state.statusByCommentId,
          [action.meta.request.commentId]: Status.PENDING,
        },
        ...(action.meta.request.commentVoteUpdate.vote ? {
          votesByCommentId: {
            ...state.votesByCommentId,
            [action.meta.request.commentId]: action.meta.request.commentVoteUpdate.vote,
          },
        } : {}),
      };
    case Client.commentVoteUpdateActionStatus.Rejected:
      return {
        ...state,
        statusByCommentId: {
          ...state.statusByCommentId,
          [action.meta.request.commentId]: Status.REJECTED,
        },
        ...(action.meta.request.commentVoteUpdate.vote ? {
          votesByCommentId: {
            ...state.votesByCommentId,
            [action.meta.request.commentId]: getPreviousVote(action).vote || Client.VoteOption.None,
          },
        } : {}),
      };
    case Client.commentCreateActionStatus.Fulfilled:
    case Admin.commentCreateAdminActionStatus.Fulfilled:
    case Client.commentVoteUpdateActionStatus.Fulfilled:
      const vote = (action.type === Client.commentCreateActionStatus.Fulfilled || action.type === Admin.commentCreateAdminActionStatus.Fulfilled)
        ? action.payload.vote : action.payload.comment.vote;
      const commentId = (action.type === Client.commentCreateActionStatus.Fulfilled || action.type === Admin.commentCreateAdminActionStatus.Fulfilled)
        ? action.payload.commentId : action.payload.comment.commentId;
      return {
        ...state,
        statusByCommentId: {
          ...state.statusByCommentId,
          [commentId]: Status.FULFILLED,
        },
        ...(vote ? {
          votesByCommentId: {
            ...state.votesByCommentId,
            [commentId]: vote,
          },
        } : {}),
      };
    case Client.ideaCommentSearchActionStatus.Fulfilled:
    case Admin.commentSearchAdminActionStatus.Fulfilled:
      const results = (action.payload.results as Client.CommentWithVote[]);
      return {
        ...state,
        statusByCommentId: {
          ...state.statusByCommentId,
          ...results.reduce(
            (byCommentId, comment) => {
              byCommentId[comment.commentId] = Status.FULFILLED;
              return byCommentId;
            }, {}),
        },
        votesByCommentId: {
          ...state.votesByCommentId,
          ...results.reduce(
            (votesByCommentId, comment) => {
              if (comment.vote) votesByCommentId[comment.commentId] = comment.vote;
              return votesByCommentId;
            }, {}),
        },
      };
    case Client.userBindActionStatus.Fulfilled:
    case Client.userBindSlugActionStatus.Fulfilled:
    case Client.configAndUserBindSlugActionStatus.Fulfilled:
      // An anonymous server render marks everything as loaded without any vote
      return action.payload.user ? stateCommentVotesDefault : state;
    case Client.userLoginActionStatus.Fulfilled:
    case Client.userCreateActionStatus.Fulfilled:
    case Client.userLogoutActionStatus.Fulfilled:
    case Client.userDeleteActionStatus.Fulfilled:
      return { // Clear on login/logout
        statusByCommentId: {},
        votesByCommentId: {},
      };
    default:
      return state;
  }
}

export interface StateCredits {
  transactionSearch: {
    searchKey?: string;
    status?: Status;
    transactions?: Client.Transaction[];
    cursor?: string;
  };
  myBalance: {
    status?: Status;
    balance?: number;
  };
}

const stateCreditsDefault = {
  transactionSearch: {},
  myBalance: {},
};

function reducerCredits(state: StateCredits = stateCreditsDefault, action: AllActions): StateCredits {
  switch (action.type) {
    case Client.transactionSearchActionStatus.Pending:
      return {
        ...state,
        transactionSearch: {
          ...state.transactionSearch,
          status: Status.PENDING,
          searchKey: getSearchKey(action.meta.request.transactionSearch),
        },
      };
    case Client.transactionSearchActionStatus.Rejected:
      return {
        ...state,
        transactionSearch: {
          ...state.transactionSearch,
          status: Status.REJECTED,
          searchKey: getSearchKey(action.meta.request.transactionSearch),
        },
      };
    case Client.transactionSearchActionStatus.Fulfilled:
      if (isOutdatedPage(action.meta.request.cursor, state.transactionSearch.cursor)) return state;
      return {
        ...state,
        transactionSearch: {
          status: Status.FULFILLED,
          searchKey: getSearchKey(action.meta.request.transactionSearch),
          transactions: (action.meta.request.cursor !== undefined && action.meta.request.cursor === state.transactionSearch.cursor)
            ? [ // Append results
              ...(state.transactionSearch.transactions || []),
              ...action.payload.results,
            ] : ( // Replace results
              action.payload.results
            ),
          cursor: action.payload.cursor,
        },
        myBalance: {
          status: Status.FULFILLED,
          balance: action.payload.balance.balance,
        },
      };
    case Client.ideaVoteUpdateActionStatus.Fulfilled:
      return {
        ...state,
        ...(action.payload.balance !== undefined ? {
          myBalance: {
            status: Status.FULFILLED,
            balance: action.payload.balance.balance,
          },
        } : {}),
        ...(action.payload.transaction !== undefined ? {
          transactionSearch: {},
        } : {}),
      };
    case Client.userBindActionStatus.Fulfilled:
    case Client.userBindSlugActionStatus.Fulfilled:
    case Client.configAndUserBindSlugActionStatus.Fulfilled:
      if (!action.payload.user) return state;
      return {
        ...state,
        myBalance: {
          status: Status.FULFILLED,
          balance: action.payload.user.balance,
        },
      };
    case Client.userLoginActionStatus.Fulfilled:
    case Client.userCreateActionStatus.Fulfilled:
      const balance = action.type === Client.userCreateActionStatus.Fulfilled
        ? action.payload.user?.balance : action.payload.balance;
      if (balance === undefined) return state;
      return {
        ...state,
        myBalance: {
          status: Status.FULFILLED,
          balance,
        },
      };
    case Client.userLogoutActionStatus.Fulfilled:
    case Client.userDeleteActionStatus.Fulfilled:
      return {
        ...state,
        transactionSearch: {}, // Clear on logout
        myBalance: {}, // Clear on logout
      };
    case Admin.userUpdateAdminActionStatus.Fulfilled:
      if (action.meta.request.userUpdateAdmin.transactionCreate
        && action.meta.request.userId === action.meta['viewerUserId']) {
        return {
          ...state,
          transactionSearch: {}, // Clear instead of merging
          myBalance: {
            status: Status.FULFILLED,
            balance: action.payload.balance,
          },
        };
      }
      return state;
    default:
      return state;
  }
}

export interface StateNotifications {
  notificationSearch: {
    status?: Status;
    notifications?: Client.Notification[];
    cursor?: string;
  };
}

const stateNotificationsDefault = {
  notificationSearch: {},
};

function reducerNotifications(state: StateNotifications = stateNotificationsDefault, action: AllActions): StateNotifications {
  switch (action.type) {
    case Client.notificationSearchActionStatus.Pending:
      return {
        ...state,
        notificationSearch: {
          ...state.notificationSearch,
          status: Status.PENDING,
        },
      };
    case Client.notificationSearchActionStatus.Rejected:
      return {
        ...state,
        notificationSearch: {
          ...state.notificationSearch,
          status: Status.REJECTED,
        },
      };
    case Client.notificationSearchActionStatus.Fulfilled:
      if (isOutdatedPage(action.meta.request.cursor, state.notificationSearch.cursor)) return state;
      return {
        ...state,
        notificationSearch: {
          status: Status.FULFILLED,
          notifications: (action.meta.request.cursor !== undefined && action.meta.request.cursor === state.notificationSearch.cursor)
            ? [ // Append results
              ...(state.notificationSearch.notifications || []),
              ...action.payload.results,
            ] : ( // Replace results
              action.payload.results
            ),
          cursor: action.payload.cursor,
        },
      };
    case Client.notificationClearActionStatus.Fulfilled:
      return {
        ...state,
        notificationSearch: {
          ...state.notificationSearch,
          notifications: state.notificationSearch.notifications === undefined ? undefined :
            state.notificationSearch.notifications.filter(n => n.notificationId !== action.meta.request.notificationId),
        },
      };
    case Client.notificationClearAllActionStatus.Fulfilled:
      return {
        ...state,
        notificationSearch: {
          ...state.notificationSearch,
          notifications: [],
          cursor: undefined,
        },
      };
    default:
      return state;
  }
}

export interface StateTeammates {
  teammates?: {
    status?: Status;
    teammates?: Array<Admin.ProjectAdmin>;
    invitations?: Array<Admin.InvitationAdmin>;
  };
}

const stateTeammatesDefault = {};

function reducerTeammates(state: StateTeammates = stateTeammatesDefault, action: AllActions): StateTeammates {
  switch (action.type) {
    case Admin.projectAdminsRemoveAdminActionStatus.Fulfilled:
      const removedEmail = state.teammates?.teammates?.find(account => account.accountId === action.meta.request.accountId)?.email.toLowerCase();
      return {
        ...state,
        teammates: {
          ...state.teammates,
          teammates: state.teammates?.teammates?.filter(account => account.accountId !== action.meta.request.accountId),
          invitations: state.teammates?.invitations?.filter(invitation => invitation.invitationId !== action.meta.request.invitationId
            // Removing a teammate also revokes invitations sent to them
            && invitation.email.toLowerCase() !== removedEmail),
        },
      };
    case Admin.projectAdminsInviteAdminActionStatus.Fulfilled:
      return {
        ...state,
        teammates: {
          ...state.teammates,
          invitations: [
            // Inviting again renews the pending invitation
            ...(state.teammates?.invitations || []).filter(invitation => !invitation.invitationId
              || invitation.invitationId !== action.payload.invitation.invitationId),
            action.payload.invitation,
          ],
        },
      };
    case Admin.projectAdminsListAdminActionStatus.Pending:
      return {
        ...state,
        teammates: {
          ...state.teammates,
          status: Status.PENDING,
        },
      };
    case Admin.projectAdminsListAdminActionStatus.Rejected:
      return {
        teammates: {
          ...state.teammates,
          status: Status.REJECTED,
        },
      };
    case Admin.projectAdminsListAdminActionStatus.Fulfilled:
      return {
        ...state,
        teammates: {
          status: Status.FULFILLED,
          teammates: action.payload.admins,
          invitations: action.payload.invitations,
        },
      };
    default:
      return state;
  }
}

export interface ReduxState {
  projectId: string | null;
  settings: StateSettings;
  conf: StateConf;
  drafts: StateDrafts;
  ideas: StateIdeas;
  comments: StateComments;
  users: StateUsers;
  votes: StateVotes;
  commentVotes: StateCommentVotes;
  credits: StateCredits;
  notifications: StateNotifications;
  teammates: StateTeammates;
}

const viewerStateDefault = {
  drafts: stateDraftsDefault,
  ideas: stateIdeasDefault,
  comments: stateCommentsDefault,
  users: stateUsersDefault,
  votes: stateVotesDefault,
  commentVotes: stateCommentVotesDefault,
  credits: stateCreditsDefault,
  notifications: stateNotificationsDefault,
  teammates: stateTeammatesDefault,
};

/** Whether another person uses this page from now on. Signing in without anyone signed in before is not a change. */
const isViewerChanged = (viewerUserId: string | undefined, action: AllActions): boolean => {
  if (!viewerUserId) return false;
  switch (action.type) {
    case Client.userLogoutActionStatus.Fulfilled:
    case Client.userDeleteActionStatus.Fulfilled:
      return true;
    case Client.userLoginActionStatus.Fulfilled:
      return action.payload.userId !== viewerUserId;
    case Client.userCreateActionStatus.Fulfilled:
    case Client.userBindActionStatus.Fulfilled:
    case Client.userBindSlugActionStatus.Fulfilled:
    case Client.configAndUserBindSlugActionStatus.Fulfilled:
      return !!action.payload.user && action.payload.user.userId !== viewerUserId;
    default:
      return false;
  }
};

/** Whether it belongs to a request made for whoever used this page before. */
const isOfPreviousViewer = (viewerUserId: string | undefined, action: AllActions): boolean => {
  switch (action.type) {
    case Admin.projectCreateAdminActionStatus.Fulfilled:
    case Admin.configGetAdminActionStatus.Fulfilled:
      return false;
    default:
      const requestedByUserId = action['meta']?.viewerUserId;
      return !!requestedByUserId && requestedByUserId !== viewerUserId;
  }
};

export const reducers = (state: any, action: AllActions): any => {
  const viewerUserId = (state as ReduxState | undefined)?.users.viewerUserId;
  if (isOfPreviousViewer(viewerUserId, action)) return state;
  return reducersCombined(isViewerChanged(viewerUserId, action) ? { ...state, ...viewerStateDefault } : state, action);
};

const reducersCombined = combineReducers({
  projectId: reducerProjectId,
  settings: reducerSettings,
  conf: reducerConf,
  drafts: reducerDrafts,
  ideas: reducerIdeas,
  comments: reducerComments,
  users: reducerUsers,
  votes: reducerVotes,
  commentVotes: reducerCommentVotes,
  credits: reducerCredits,
  notifications: reducerNotifications,
  teammates: reducerTeammates,
  ...({
    loadingBar: loadingBarReducer,
  } as {}),
});
