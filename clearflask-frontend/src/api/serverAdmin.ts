// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
import { isEqual } from 'lodash';
import { loadingBarMiddleware } from 'react-redux-loading-bar';
import { applyMiddleware, combineReducers, compose, createStore, Store, StoreEnhancer } from 'redux';
import reduxPromiseMiddleware from 'redux-promise-middleware';
import thunk from 'redux-thunk';
import * as ConfigEditor from '../common/config/configEditor';
import { AllTourActions, reducerTour, ReduxStateTour, stateTourDefault } from '../common/tour';
import WebNotification from '../common/notification/webNotification';
import { applyChanges } from '../common/util/applyChanges';
import Cache from '../common/util/cache';
import { fetchWithCookieRecovery } from '../common/util/cookieRecovery';
import debounce from '../common/util/debounce';
import { detectEnv, Environment } from '../common/util/detectEnv';
import { htmlDataRetrieve } from '../common/util/htmlData';
import windowIso, { StoresStateSerializable } from '../common/windowIso';
import * as Admin from './admin';
import * as Client from './client';
import { DispatchProps, Server, Status } from './server';
import ServerMock from './serverMock';
import { getCastleApiMiddleware } from '../site/Castle';

export const DemoUpdateDelay = 300;

export interface Project {
  projectId: string;
  configVersion: string;
  user: Client.UserMeWithBalance;
  editor: ConfigEditor.Editor;
  server: Server;

  hasUnsavedChanges(): boolean;

  subscribeToUnsavedChanges: (subscriber: () => void) => () => void;

  /**
   * @param publishedConfig If newConfig is the result of publishing, the config that was sent. Changes made since are kept.
   */
  resetUnsavedChanges(newConfig: Admin.VersionedConfigAdmin, publishedConfig?: Admin.ConfigAdmin);
}

export type AllActionsAdmin = Admin.Actions | AllTourActions | billingClearAction | accountChangedAction | llmSetMessageAction;

export default class ServerAdmin {
  static instance: ServerAdmin | undefined;

  readonly projects: { [projectId: string]: Project } = {};
  readonly signedInProjects = new WeakSet<Project>();
  isReloading: boolean = false;
  // Account whose data is held in memory, kept while signed out
  lastAccountId?: string;
  signedInAccountId?: string;
  readonly dispatcherAdmin: Admin.Dispatcher;
  readonly dispatchDebounceCache = new Cache(1000);
  readonly store: Store<ReduxStateAdmin, AllActionsAdmin>;

  constructor() {
    if (ServerAdmin.instance !== undefined) throw Error('ServerAdmin singleton instantiating second time');

    const castleMiddleware = getCastleApiMiddleware()
    const apiConf: Admin.ConfigurationParameters = {
      // On the server this instance outlives the request that created it, while
      // fetch belongs to the request being rendered
      fetchApi: windowIso.isSsr
        ? (...args) => windowIso.fetch(...args)
        : fetchWithCookieRecovery(windowIso.fetch.bind(windowIso)),
      basePath: Server.augmentApiBasePath(Admin.BASE_PATH),
      middleware: !!castleMiddleware ? [castleMiddleware] : [],
    };
    var apiOverride: Client.ApiInterface & Admin.ApiInterface | undefined;
    if (detectEnv() === Environment.DEVELOPMENT_FRONTEND) {
      apiOverride = ServerMock.get();
    }
    this.dispatcherAdmin = new Admin.Dispatcher(
      msg => Server._dispatch(msg, this.store),
      new Admin.Api(new Admin.Configuration(apiConf), apiOverride));

    const storeMiddleware = ServerAdmin.createStoreMiddleware(false, 'main');
    if (windowIso.isSsr) {
      windowIso.storesState.serverAdminStore = windowIso.storesState.serverAdminStore
        || createStore(reducersAdmin, ServerAdmin._initialState(), storeMiddleware);
      this.store = windowIso.storesState.serverAdminStore;
    } else {
      const preloadedState = (htmlDataRetrieve('__SSR_STORE_INITIAL_STATE__') as StoresStateSerializable | undefined)?.serverAdminStore
        || ServerAdmin._initialState();
      this.store = createStore(reducersAdmin, preloadedState, storeMiddleware);
      this.onAccountStateChange();
      this.store.subscribe(() => this.onAccountStateChange());
    }
  }

  static get(): ServerAdmin {
    if (ServerAdmin.instance === undefined) {
      ServerAdmin.instance = new ServerAdmin();
    }
    return ServerAdmin.instance;
  }

  getStore(): Store<ReduxStateAdmin, AllActionsAdmin> {
    return this.store;
  }

  static createStoreMiddleware(isProject: boolean, name: string): StoreEnhancer {
    var storeMiddleware = isProject
      ? applyMiddleware(thunk, reduxPromiseMiddleware, loadingBarMiddleware())
      : applyMiddleware(thunk, reduxPromiseMiddleware);
    if (!windowIso.isSsr) {
      const composeEnhancers =
        windowIso['__REDUX_DEVTOOLS_EXTENSION_COMPOSE__']
          ? windowIso['__REDUX_DEVTOOLS_EXTENSION_COMPOSE__']({
            serialize: true,
            name,
          })
          : compose;
      storeMiddleware = composeEnhancers(storeMiddleware);
    }
    return storeMiddleware;
  }

  getServers(): Server[] {
    return Object.values(this.projects).map(p => p.server);
  }

  dispatchAdmin(props: DispatchProps = {}): Promise<Admin.Dispatcher> {
    return Server.__dispatch(props, this.dispatcherAdmin, this.dispatchDebounceCache);
  }

  getProject(projectId: string): Project | undefined {
    return this.projects[projectId];
  }

  getOrCreateProject(projectId: string): Project {
    var project = this.projects[projectId];
    if (!project) {
      const bind = this.getStore().getState().configs.configs.byProjectId?.[projectId];
      if (!bind) throw new Error('Cannot find project by ID: ' + projectId);
      const versionedConfigAdmin: Admin.VersionedConfigAdmin = bind.config;
      const loggedInUser: Client.UserMeWithBalance = bind.user;
      WebNotification.getInstance().setServerPublicKey(bind.browserPushPublicKey);
      const server = new Server(
        projectId,
        { suppressSetTitle: true });
      const editor = new ConfigEditor.EditorImpl(this.isSuperAdminLoggedIn(), versionedConfigAdmin.config);
      var hasUnsavedChanges = false;
      server.subscribeToChanges(editor, DemoUpdateDelay);
      const subscribers: (() => void)[] = [];
      editor.subscribe(() => {
        if (!hasUnsavedChanges) {
          hasUnsavedChanges = true;
          subscribers.forEach(subscriber => subscriber());
        }
      });
      !windowIso.isSsr && windowIso.addEventListener('beforeunload', e => {
        if (!hasUnsavedChanges || this.isReloading || this.projects[projectId] !== project) return undefined;
        const confirmationMessage = 'If you leave before publishing, your changes will be lost.';
        //Gecko + IE
        if ((e || windowIso['event'])) {
          (e || windowIso['event']).returnValue = confirmationMessage;
        }
        //Gecko + Webkit, Safari, Chrome etc.
        return confirmationMessage;
      });
      project = {
        projectId: projectId,
        configVersion: versionedConfigAdmin.version,
        user: loggedInUser,
        editor: editor,
        server: server,
        hasUnsavedChanges: () => hasUnsavedChanges,
        subscribeToUnsavedChanges: subscriber => {
          subscribers.push(subscriber);
          return () => {
            const subscriberIndex = subscribers.findIndex(subscriber);
            if (subscriberIndex !== -1) subscribers.splice(subscriberIndex, 1);
          };
        },
        resetUnsavedChanges: (newConfig, publishedConfig) => {
          const currentConfig = project.editor.getConfig();
          const changedSincePublish = !!publishedConfig && !isEqual(currentConfig, publishedConfig);
          project.configVersion = newConfig.version;
          project.editor.setConfig(changedSincePublish
            ? applyChanges(publishedConfig, currentConfig, newConfig.config)
            : newConfig.config);
          hasUnsavedChanges = changedSincePublish;
          subscribers.forEach(subscriber => subscriber());
        },
      };
      this.projects[projectId] = project;

      // Simulate config get and bind
      const action: Client.configAndUserBindSlugActionFulfilled = {
        type: Client.configAndUserBindSlugActionStatus.Fulfilled,
        meta: {
          action: Client.Action.configAndUserBindSlug,
          request: { slug: versionedConfigAdmin.config.slug, userBind: {} },
        },
        payload: {
          projectId,
          config: versionedConfigAdmin,
          user: loggedInUser,
          browserPushPublicKey: bind.browserPushPublicKey,
        },
      };
      project.server.getStore().dispatch(action);
    }

    return project;
  }

  static _initialState(): any {
    const state: ReduxStateAdmin = {
      account: stateAccountDefault,
      plans: statePlansDefault,
      configs: stateConfigsDefault,
      legal: stateLegalDefault,
      tour: stateTourDefault,
      invitations: stateInvitationsDefault,
      llm: stateLlmDefault,
    };
    return state;
  }

  removeProject(projectId: string): void {
    delete this.projects[projectId];
  }

  /**
   * With many projects not all of them are signed in to at once, call when a project is opened.
   */
  async signInIfPending(projectId: string): Promise<void> {
    const bind = this.getStore().getState().configs.configs.byProjectId?.[projectId];
    const project = this.projects[projectId];
    if (!bind?.isSignInPending || !project || this.signedInProjects.has(project)) return;
    this.signedInProjects.add(project);
    try {
      await (await project.server.dispatch()).userBindSlug({ slug: bind.config.config.slug, userBind: {} });
    } catch (er) {
      this.signedInProjects.delete(project);
    }
  }

  /**
   * Project stores, editors and their users stay in memory for the lifetime of the page, so
   * a full page load is needed to not carry them over to the next account.
   */
  reloadForAccountChange(): void {
    // Cancelling the unsaved changes prompt would keep the previous account's data
    this.isReloading = true;
    if (!windowIso.isSsr) windowIso.location.reload();
  }

  /**
   * The account can also change without an explicit sign out: the session expires, or another
   * tab signs in. Signing back in to the same account keeps its unsaved changes.
   */
  onAccountStateChange(): void {
    const accountId = this.store.getState().account.account.account?.accountId;
    const signedInAccountId = this.signedInAccountId;
    this.signedInAccountId = accountId;
    if (!accountId) return;
    const lastAccountId = this.lastAccountId;
    this.lastAccountId = accountId;
    if (!lastAccountId || lastAccountId === accountId) return;

    Object.keys(this.projects).forEach(projectId => this.removeProject(projectId));
    this.store.dispatch({ type: 'accountChanged' });
    // Pages of the previous account are still open. After a sign in form there are none, and
    // reloading would interrupt its redirect.
    if (signedInAccountId) this.reloadForAccountChange();
  }

  isSuperAdminLoggedIn(): boolean {
    const state = this.store.getState();
    return !!state.account.isSuperAdmin || !!state.account.account.account?.isSuperAdmin;
  }

  isAdminLoggedIn(): boolean {
    const state = this.store.getState();
    return !!state.account.account.account?.accountId;
  }

  _onForbidenAttemptRebindDebounced = debounce(async (server?: Server) => {
    if (this.store.getState().account.account.account) {
      const dispatcherAdmin = await this.dispatchAdmin();
      const result = await dispatcherAdmin.accountBindAdmin({ accountBindAdmin: {} });
      if (result.account) {
        await dispatcherAdmin.configGetAllAndUserBindAllAdmin();
        for (const project of Object.values(this.projects)) {
          if (this.signedInProjects.delete(project)) await this.signInIfPending(project.projectId);
        }
      }
    } else {
      // A portal has its own server which is not among the projects of a dashboard
      for (const s of new Set([...this.getServers(), ...(server ? [server] : [])])) {
        const slug = s.getStore().getState().conf.conf?.slug;
        if (slug) {
          await (await s.dispatch()).configAndUserBindSlug({ slug, userBind: {} });
        }
      }
    }
  }, 10000, true);

  onForbidenAttemptRebind(server?: Server) {
    this._onForbidenAttemptRebindDebounced(server);
  }
}

interface billingClearAction {
  type: 'billingClear';
}

interface accountChangedAction {
  type: 'accountChanged';
}

export interface StateAccount {
  isSuperAdmin: boolean;
  account: {
    status?: Status;
    account?: Admin.AccountAdmin;
  };
  billing: {
    status?: Status;
    billing?: Admin.AccountBilling;
  };
}

const stateAccountDefault = {
  isSuperAdmin: false,
  account: {},
  billing: {},
};

function reducerAccount(state: StateAccount = stateAccountDefault, action: AllActionsAdmin): StateAccount {
  switch (action.type) {
    case Admin.accountSignupAdminActionStatus.Pending:
    case Admin.accountLoginAdminActionStatus.Pending:
    case Admin.accountLoginAsSuperAdminActionStatus.Pending:
    case Admin.accountBindAdminActionStatus.Pending:
      return {
        ...state,
        account: {
          ...state.account,
          status: Status.PENDING,
        },
      };
    case Admin.accountSignupAdminActionStatus.Rejected:
    case Admin.accountLoginAdminActionStatus.Rejected:
    case Admin.accountLoginAsSuperAdminActionStatus.Rejected:
    case Admin.accountBindAdminActionStatus.Rejected:
      return {
        ...state,
        account: {
          ...state.account,
          status: Status.REJECTED,
        },
      };
    case Admin.accountSignupAdminActionStatus.Fulfilled:
    case Admin.accountLoginAdminActionStatus.Fulfilled:
    case Admin.accountLoginAsSuperAdminActionStatus.Fulfilled:
    case Admin.accountVerifyEmailAdminActionStatus.Fulfilled:
    case Admin.accountResendVerificationAdminActionStatus.Fulfilled:
    case Admin.accountUpdateAdminActionStatus.Fulfilled:
    case Admin.accountAcceptCouponAdminActionStatus.Fulfilled:
    case Admin.accountUpdateSuperAdminActionStatus.Fulfilled:
      return {
        ...state,
        isSuperAdmin: !!state.isSuperAdmin || !!action.payload.isSuperAdmin,
        account: {
          status: Status.FULFILLED,
          account: action.payload,
        },
        billing: {},
      };
    case Admin.accountBindAdminActionStatus.Fulfilled:
      return {
        ...state,
        isSuperAdmin: !!state.isSuperAdmin || !!action.payload.isSuperAdmin || !!action.payload.account?.isSuperAdmin,
        account: {
          status: Status.FULFILLED,
          account: action.payload.account,
        },
      };
    case Admin.accountBillingAdminActionStatus.Pending:
      return {
        ...state,
        billing: {
          ...state.billing,
          status: Status.PENDING,
        },
      };
    case Admin.accountBillingAdminActionStatus.Rejected:
      return {
        ...state,
        billing: {
          ...state.billing,
          status: Status.REJECTED,
        },
      };
    case Admin.accountBillingAdminActionStatus.Fulfilled:
      return {
        ...state,
        account: !state.account.account ? state.account : {
          ...state.account,
          account: {
            ...state.account.account,
            subscriptionStatus: action.payload.subscriptionStatus,
            basePlanId: action.payload.plan.basePlanId,
          },
        },
        billing: {
          status: Status.FULFILLED,
          billing: action.payload,
        },
      };
    case Admin.accountLogoutAdminActionStatus.Pending:
    case Admin.accountLogoutAdminActionStatus.Rejected:
    case Admin.accountLogoutAdminActionStatus.Fulfilled:
      return stateAccountDefault;
    case Admin.accountDeleteAdminActionStatus.Fulfilled:
      return {
        ...stateAccountDefault,
        isSuperAdmin: state.isSuperAdmin,
      };
    case Admin.accountAttrsUpdateAdminActionStatus.Fulfilled:
      return {
        ...state,
        account: {
          status: Status.FULFILLED,
          account: action.payload,
        },
      };
    case 'accountChanged':
      return {
        ...state,
        isSuperAdmin: !!state.account.account?.isSuperAdmin,
        billing: {},
      };
    case 'billingClear':
      return {
        ...state,
        billing: {},
      };
    default:
      return state;
  }
}

export interface StatePlans {
  plans: {
    status?: Status;
    plans?: Admin.Plan[];
    featuresTable?: Admin.FeaturesTable;
    featuresTableSelfhost?: Admin.FeaturesTable;
  };
  changeOptions: {
    status?: Status;
  };
}

const statePlansDefault = {
  plans: {},
  changeOptions: {},
};

function reducerPlans(state: StatePlans = statePlansDefault, action: AllActionsAdmin): StatePlans {
  switch (action.type) {
    case Admin.plansGetActionStatus.Pending:
      return {
        ...state,
        plans: {
          ...state.plans,
          status: Status.PENDING,
        },
      };
    case Admin.plansGetActionStatus.Rejected:
      return {
        ...state,
        plans: {
          ...state.plans,
          status: Status.REJECTED,
        },
      };
    case Admin.plansGetActionStatus.Fulfilled:
      return {
        ...state,
        plans: {
          status: Status.FULFILLED,
          plans: action.payload.plans,
          featuresTable: action.payload.featuresTable,
          featuresTableSelfhost: action.payload.featuresTableSelfhost,
        },
      };
    default:
      return state;
  }
}

export interface StateConfigs {
  configs: {
    status?: Status;
    byProjectId?: { [projectId: string]: Admin.ConfigAndBindAllResultByProjectId };
  };
}

const stateConfigsDefault = {
  configs: {},
};

function reducerConfigs(state: StateConfigs = stateConfigsDefault, action: AllActionsAdmin): StateConfigs {
  switch (action.type) {
    case Admin.configGetAllAndUserBindAllAdminActionStatus.Pending:
      return {
        ...state,
        configs: {
          ...state.configs,
          status: Status.PENDING,
        },
      };
    case Admin.configGetAllAndUserBindAllAdminActionStatus.Rejected:
      return {
        ...state,
        configs: {
          ...state.configs,
          status: Status.REJECTED,
        },
      };
    case Admin.configGetAllAndUserBindAllAdminActionStatus.Fulfilled:
      return {
        ...state,
        configs: {
          status: Status.FULFILLED,
          byProjectId: action.payload.byProjectId,
        },
      };
    case Admin.configGetAdminActionStatus.Fulfilled:
    case Admin.configSetAdminActionStatus.Fulfilled:
      if (!state.configs.byProjectId?.[action.payload.config.projectId]) return state;
      return {
        ...state,
        configs: {
          ...state.configs,
          byProjectId: {
            ...state.configs.byProjectId,
            [action.payload.config.projectId]: {
              ...state.configs.byProjectId[action.payload.config.projectId],
              config: action.payload,
            },
          },
        },
      };
    case Admin.projectCreateAdminActionStatus.Fulfilled:
      return {
        ...state,
        configs: {
          ...state.configs,
          byProjectId: {
            ...state.configs.byProjectId,
            [action.payload.projectId]: {
              config: action.payload.config,
              user: action.payload.user,
              isExternal: false,
              browserPushPublicKey: action.payload.browserPushPublicKey,
            },
          },
        },
      };
    case Admin.projectDeleteAdminActionStatus.Fulfilled:
      const {
        [action.meta.request.projectId]: removedConfig,
        ...projectsWithoutDeleted
      } = state.configs.byProjectId || {};
      return {
        ...state,
        configs: {
          ...state.configs,
          byProjectId: projectsWithoutDeleted,
        },
      };
    case Admin.accountLogoutAdminActionStatus.Pending:
    case Admin.accountLogoutAdminActionStatus.Rejected:
    case Admin.accountLogoutAdminActionStatus.Fulfilled:
    case Admin.accountDeleteAdminActionStatus.Fulfilled:
    case Admin.accountLoginAsSuperAdminActionStatus.Fulfilled:
    case 'accountChanged':
      return stateConfigsDefault;
    default:
      return state;
  }
}

export interface StateLegal {
  status?: Status;
  legal?: Admin.LegalResponse;
}

const stateLegalDefault = {};

function reducerLegal(state: StateLegal = stateLegalDefault, action: AllActionsAdmin): StateLegal {
  switch (action.type) {
    case Admin.legalGetActionStatus.Pending:
      return {
        ...state,
        status: Status.PENDING,
      };
    case Admin.legalGetActionStatus.Rejected:
      return {
        ...state,
        status: Status.REJECTED,
      };
    case Admin.legalGetActionStatus.Fulfilled:
      return {
        status: Status.FULFILLED,
        legal: action.payload,
      };
    default:
      return state;
  }
}

export interface StateInvitations {
  byId: {
    [invitationId: string]: {
      status?: Status;
      invitation?: Admin.InvitationResult;
    }
  };
}

const stateInvitationsDefault = {
  byId: {},
};

function reducerInvitations(state: StateInvitations = stateInvitationsDefault, action: AllActionsAdmin): StateInvitations {
  switch (action.type) {
    case Admin.accountViewInvitationAdminActionStatus.Pending:
      return {
        ...state,
        byId: {
          ...state.byId,
          [action.meta.request.invitationId]: {
            ...state.byId[action.meta.request.invitationId],
            status: Status.PENDING,
          },
        },
      };
    case Admin.accountViewInvitationAdminActionStatus.Rejected:
      return {
        ...state,
        byId: {
          ...state.byId,
          [action.meta.request.invitationId]: {
            status: Status.REJECTED,
          },
        },
      };
    case Admin.accountViewInvitationAdminActionStatus.Fulfilled:
      return {
        ...state,
        byId: {
          ...state.byId,
          [action.meta.request.invitationId]: {
            status: Status.FULFILLED,
            invitation: action.payload,
          },
        },
      };
    case Admin.accountAcceptInvitationAdminActionStatus.Fulfilled:
      if (!state.byId[action.meta.request.invitationId].invitation) return state;
      return {
        ...state,
        byId: {
          ...state.byId,
          [action.meta.request.invitationId]: {
            ...state.byId[action.meta.request.invitationId],
            invitation: {
              ...state.byId[action.meta.request.invitationId].invitation!,
              isAcceptedByYou: true,
            },
          },
        },
      };
    case Admin.accountSignupAdminActionStatus.Fulfilled:
    case Admin.accountBindAdminActionStatus.Fulfilled:
      const invitationIdAcceptedAsPartOfSignup = action.type === Admin.accountBindAdminActionStatus.Fulfilled
        ? (!!action.payload.created && action.meta.request.accountBindAdmin.oauthToken?.invitationId)
        : (action.meta.request.accountSignupAdmin.invitationId);
      const signupAccount = action.type === Admin.accountBindAdminActionStatus.Fulfilled ? action.payload.account : action.payload;
      if (signupAccount?.pendingInvitationId) return state;
      if (!invitationIdAcceptedAsPartOfSignup) return state;
      if (!state.byId[invitationIdAcceptedAsPartOfSignup]?.invitation) return state;
      return {
        ...state,
        byId: {
          ...state.byId,
          [invitationIdAcceptedAsPartOfSignup]: {
            ...state.byId[invitationIdAcceptedAsPartOfSignup],
            invitation: {
              ...state.byId[invitationIdAcceptedAsPartOfSignup].invitation!,
              isAcceptedByYou: true,
            },
          },
        },
      };
    case Admin.accountLogoutAdminActionStatus.Fulfilled:
    case Admin.accountDeleteAdminActionStatus.Fulfilled:
    case Admin.accountLoginAsSuperAdminActionStatus.Fulfilled:
    case 'accountChanged':
      return stateInvitationsDefault;
    default:
      return state;
  }
}

export interface llmSetMessageAction {
  type: 'llmSetMessage';
  payload: {
    projectId: string;
    convoId: string;
    message: Admin.ConvoMessage;
  };
}

export interface StateLlm {
  byProjectId: {
    [projectId: string]: {
      convoList?: {
        status?: Status;
        convos?: Array<Admin.Convo>;
      };
      convoDetailsByConvoId?: {
        [convoId: string]: {
          status?: Status;
          messages?: Admin.ConvoMessage[];
          upcomingMessageId?: string;
        };
      };
      prompt?: {
        status?: Status;
        prompt?: string;
      };
    }
  };
}

const stateLlmDefault: StateLlm = {
  byProjectId: {},
};

function reducerLlm(state: StateLlm = stateLlmDefault, action: AllActionsAdmin): StateLlm {
  switch (action.type) {
    case Admin.convoListAdminActionStatus.Fulfilled:
      return {
        ...state,
        byProjectId: {
          ...state.byProjectId,
          [action.meta.request.projectId]: {
            ...state.byProjectId[action.meta.request.projectId],
            convoList: {
              status: Status.FULFILLED,
              // Newest first, same as where new ones are added
              convos: action.payload.results.sort((l, r) => r.created.valueOf() - l.created.valueOf()),
            },
          },
        },
      };
    case Admin.convoListAdminActionStatus.Pending:
      return {
        ...state,
        byProjectId: {
          ...state.byProjectId,
          [action.meta.request.projectId]: {
            ...state.byProjectId[action.meta.request.projectId],
            convoList: {
              ...state.byProjectId[action.meta.request.projectId]?.convoList,
              status: Status.PENDING,
            },
          },
        },
      };
    case Admin.convoListAdminActionStatus.Rejected:
      return {
        ...state,
        byProjectId: {
          ...state.byProjectId,
          [action.meta.request.projectId]: {
            ...state.byProjectId[action.meta.request.projectId],
            convoList: {
              ...state.byProjectId[action.meta.request.projectId]?.convoList,
              status: Status.REJECTED,
            },
          },
        },
      };
    case Admin.convoDetailsAdminActionStatus.Fulfilled:
      const convoDetailsPrevious = state.byProjectId[action.meta.request.projectId]?.convoDetailsByConvoId?.[action.meta.request.convoId];
      const convoMessageIds = new Set(action.payload.results.map(message => message.messageId));
      return {
        ...state,
        byProjectId: {
          ...state.byProjectId,
          [action.meta.request.projectId]: {
            ...state.byProjectId[action.meta.request.projectId],
            convoDetailsByConvoId: {
              ...state.byProjectId[action.meta.request.projectId]?.convoDetailsByConvoId,
              [action.meta.request.convoId]: {
                ...convoDetailsPrevious,
                status: Status.FULFILLED,
                messages: [
                  ...action.payload.results,
                  // Added while this was loading
                  ...(convoDetailsPrevious?.messages || []).filter(message => !convoMessageIds.has(message.messageId)),
                ].sort((l, r) => l.created.valueOf() - r.created.valueOf()),
                upcomingMessageId: action.payload.pendingMessageId
                  || (convoDetailsPrevious?.upcomingMessageId && !convoMessageIds.has(convoDetailsPrevious.upcomingMessageId)
                    ? convoDetailsPrevious.upcomingMessageId : undefined),
              },
            },
          },
        },
      };
    case Admin.convoDetailsAdminActionStatus.Pending:
      return {
        ...state,
        byProjectId: {
          ...state.byProjectId,
          [action.meta.request.projectId]: {
            ...state.byProjectId[action.meta.request.projectId],
            convoDetailsByConvoId: {
              ...state.byProjectId[action.meta.request.projectId]?.convoDetailsByConvoId,
              [action.meta.request.convoId]: {
                ...state.byProjectId[action.meta.request.projectId]?.convoDetailsByConvoId?.[action.meta.request.convoId],
                status: Status.PENDING,
              },
            },
          },
        },
      };
    case Admin.convoDetailsAdminActionStatus.Rejected:
      return {
        ...state,
        byProjectId: {
          ...state.byProjectId,
          [action.meta.request.projectId]: {
            ...state.byProjectId[action.meta.request.projectId],
            convoDetailsByConvoId: {
              ...state.byProjectId[action.meta.request.projectId]?.convoDetailsByConvoId,
              [action.meta.request.convoId]: {
                ...state.byProjectId[action.meta.request.projectId]?.convoDetailsByConvoId?.[action.meta.request.convoId],
                status: Status.REJECTED,
              },
            },
          },
        },
      };
    case Admin.convoDeleteAdminActionStatus.Fulfilled:
      return {
        ...state,
        byProjectId: {
          ...state.byProjectId,
          [action.meta.request.projectId]: {
            ...state.byProjectId[action.meta.request.projectId],
            convoList: {
              ...state.byProjectId[action.meta.request.projectId]?.convoList,
              convos: state.byProjectId[action.meta.request.projectId]?.convoList?.convos?.filter(convo => convo.convoId !== action.meta.request.convoId),
            },
            convoDetailsByConvoId: {
              ...state.byProjectId[action.meta.request.projectId]?.convoDetailsByConvoId,
              [action.meta.request.convoId]: {
                ...state.byProjectId[action.meta.request.projectId]?.convoDetailsByConvoId?.[action.meta.request.convoId],
                status: Status.FULFILLED,
                messages: [],
              },
            },
          },
        },
      };
    case Admin.messageCreateAdminActionStatus.Fulfilled:
      return {
        ...state,
        byProjectId: {
          ...state.byProjectId,
          [action.meta.request.projectId]: {
            ...state.byProjectId[action.meta.request.projectId],
            convoList: action.meta.request.convoId !== 'new' ? state.byProjectId[action.meta.request.projectId]?.convoList : {
              ...state.byProjectId[action.meta.request.projectId]?.convoList,
              convos: [
                {
                  ...state.byProjectId[action.meta.request.projectId]?.convoList?.convos?.[action.payload.convoId],
                  convoId: action.payload.convoId,
                  created: action.payload.message.created,
                  title: action.payload.message.content,
                },
                ...state.byProjectId[action.meta.request.projectId]?.convoList?.convos || [],
              ],
            },
            convoDetailsByConvoId: {
              ...state.byProjectId[action.meta.request.projectId]?.convoDetailsByConvoId,
              [action.payload.convoId]: {
                ...state.byProjectId[action.meta.request.projectId]?.convoDetailsByConvoId?.[action.meta.request.convoId],
                messages: [
                  ...(state.byProjectId[action.meta.request.projectId]?.convoDetailsByConvoId?.[action.payload.convoId]?.messages || []),
                  action.payload.message,
                ],
                upcomingMessageId: action.payload.responseMessageId,
              },
            },
          },
        },
      };
    case 'llmSetMessage':
      return {
        ...state,
        byProjectId: {
          ...state.byProjectId,
          [action.payload.projectId]: {
            ...state.byProjectId[action.payload.projectId],
            convoDetailsByConvoId: {
              ...state.byProjectId[action.payload.projectId]?.convoDetailsByConvoId,
              [action.payload.convoId]: {
                ...state.byProjectId[action.payload.projectId]?.convoDetailsByConvoId?.[action.payload.convoId],
                messages: [
                  ...(state.byProjectId[action.payload.projectId]?.convoDetailsByConvoId?.[action.payload.convoId]?.messages || [])
                    .filter(message => message.messageId !== action.payload.message.messageId),
                  action.payload.message,
                ],
                upcomingMessageId: action.payload.message.messageId === state.byProjectId[action.payload.projectId]?.convoDetailsByConvoId?.[action.payload.convoId]?.upcomingMessageId
                  ? undefined
                  : state.byProjectId[action.payload.projectId]?.convoDetailsByConvoId?.[action.payload.convoId]?.upcomingMessageId,
              },
            },
          },
        },
      };
    case Admin.promptGetSuperAdminActionStatus.Pending:
      return {
        ...state,
        byProjectId: {
          ...state.byProjectId,
          [action.meta.request.projectId]: {
            ...state.byProjectId[action.meta.request.projectId],
            prompt: {
              ...state.byProjectId[action.meta.request.projectId]?.prompt,
              status: Status.PENDING,
            },
          },
        },
      };
    case Admin.promptGetSuperAdminActionStatus.Rejected:
      return {
        ...state,
        byProjectId: {
          ...state.byProjectId,
          [action.meta.request.projectId]: {
            ...state.byProjectId[action.meta.request.projectId],
            prompt: {
              ...state.byProjectId[action.meta.request.projectId]?.prompt,
              status: Status.REJECTED,
            },
          },
        },
      };
    case Admin.promptGetSuperAdminActionStatus.Fulfilled:
      return {
        ...state,
        byProjectId: {
          ...state.byProjectId,
          [action.meta.request.projectId]: {
            ...state.byProjectId[action.meta.request.projectId],
            prompt: {
              ...state.byProjectId[action.meta.request.projectId]?.prompt,
              status: Status.FULFILLED,
              prompt: action.payload.prompt,
            },
          },
        },
      };
    case Admin.accountLogoutAdminActionStatus.Fulfilled:
    case Admin.accountDeleteAdminActionStatus.Fulfilled:
    case Admin.accountLoginAsSuperAdminActionStatus.Fulfilled:
    case 'accountChanged':
      return stateLlmDefault;
    default:
      return state;
  }
}

export interface ReduxStateAdmin extends ReduxStateTour {
  account: StateAccount;
  plans: StatePlans;
  configs: StateConfigs;
  legal: StateLegal;
  invitations: StateInvitations;
  llm: StateLlm;
}

export const reducersAdmin = combineReducers({
  account: reducerAccount,
  plans: reducerPlans,
  configs: reducerConfigs,
  legal: reducerLegal,
  tour: reducerTour,
  invitations: reducerInvitations,
  llm: reducerLlm,
});
