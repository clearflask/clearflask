// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
import windowIso from '../windowIso';
import { isProd, isSelfHostLike } from './detectEnv';
import { safeWebUrl } from './safeUrl';
import randomUuid from './uuid';

const SUCCESS_LOCALSTORAGE_EVENT_KEY_PREFIX = 'login-success';
export const OAUTH_CODE_PARAM_NAME = 'code';
export const OAUTH_STATE_PARAM_NAME = 'state';
const OAUTH_START_PARAM_NAME = 'oauthStart';
const OAUTH_CSRF_SESSIONSTORAGE_KEY_PREFIX = 'oauth-state';

/** Browsers do not share the storage of an embedded page with a popup of the same site */
export const isFramed = (): boolean => !windowIso.isSsr && windowIso.self !== windowIso.top;

/** Provider that a popup opened by an embedded page has to send the user to */
export const getOAuthStartId = (): string | undefined => windowIso.isSsr ? undefined
  : new URL(windowIso.location.href).searchParams.get(OAUTH_START_PARAM_NAME) || undefined;

// OAuth config injected by server at runtime
interface OAuthConfig {
  githubAppClientId?: string;
  githubAppName?: string;
  gitlabClientId?: string;
  gitlabInstanceUrl?: string;
  jiraClientId?: string;
  slackClientId?: string;
}

declare global {
  interface Window {
    __OAUTH_CONFIG__?: OAuthConfig;
  }
}

const getOAuthConfig = (): OAuthConfig => {
  if (windowIso.isSsr) return {};
  return windowIso.__OAUTH_CONFIG__ || {};
};

// NOTE: These must match the backend GitHub App configuration
const getGitHubApp = (): { clientId?: string, name?: string } => {
  const { githubAppClientId, githubAppName } = getOAuthConfig();
  // Only our own server can use our App
  return isSelfHostLike()
    ? { clientId: githubAppClientId, name: githubAppName }
    : {
      clientId: githubAppClientId || (isProd() ? 'Iv1.4c1c98e9e6c71cae' : 'github-client-id'),
      name: githubAppName || 'clearflask',
    };
};
const getGitHubAppProvider = (): OAuthProvider => ({
  clientId: getGitHubApp().clientId || '',
  authorizeUrl: 'https://github.com/login/oauth/authorize',
});
export const isGitHubAppConfigured = (): boolean => {
  const { clientId, name } = getGitHubApp();
  return !!clientId && !!name;
};

/** GitLab instance and client ID this installation is configured with, if any */
export const getGitLabConfig = (): { instanceUrl?: string, clientId?: string } => ({
  instanceUrl: getOAuthConfig().gitlabInstanceUrl || undefined,
  clientId: getOAuthConfig().gitlabClientId || undefined,
});

// GitLab OAuth provider for the configured instance, gitlab.com by default
// NOTE: Client ID and instance must match the backend GitLab OAuth configuration
const getGitLabProvider = (): OAuthProvider => ({
  clientId: isProd()
    ? (getGitLabConfig().clientId || 'gitlab-client-id')
    : 'gitlab-client-id',
  authorizeUrl: `${(getGitLabConfig().instanceUrl || 'https://gitlab.com').replace(/\/+$/, '')}/oauth/authorize`,
  scope: 'api read_user',
});

// Jira OAuth provider for Atlassian
// NOTE: This client ID must match the backend Jira OAuth configuration
const JiraProvider: OAuthProvider = {
  clientId: isProd()
    ? (getOAuthConfig().jiraClientId || 'jira-client-id')
    : 'jira-client-id',
  authorizeUrl: 'https://auth.atlassian.com/authorize',
  // manage:jira-webhook is required to register webhooks via REST API
  // offline_access is required to keep access for longer than an hour
  scope: 'read:jira-work write:jira-work manage:jira-webhook offline_access',
};

// Slack OAuth provider
// NOTE: This client ID must match the backend Slack OAuth configuration
const SlackProvider: OAuthProvider = {
  clientId: isProd()
    ? (getOAuthConfig().slackClientId || 'slack-client-id')
    : 'slack-client-id',
  authorizeUrl: 'https://slack.com/oauth/v2/authorize',
  // incoming-webhook scope triggers channel picker during OAuth
  // History scopes (channels:history, groups:history) required to receive message events via Events API
  // channels:join required to automatically add bot to public channels
  scope: 'incoming-webhook channels:read channels:history channels:join channels:write.invites chat:write chat:write.public groups:read groups:history im:history mpim:history',
};

export type Unsubscribe = () => void;
export interface OAuthToken {
  id: string;
  code: string;
  extraData?: string;
}
export interface OAuthState {
  csrf: string;
  cid: string;
  accountType: string;
  extraData?: string;
  projectId?: string;
}
export interface OAuthProvider {
  clientId: string;
  authorizeUrl: string;
  scope?: string;
}

export interface OAuthFlowProps {
  // Set unique if you have multiple account types (ie portal, dashboard)
  accountType: string;
  redirectPath: string;
  // Set if authorizing on behalf of a project, the result is not accepted for another project
  projectId?: string;
}

const getOAuthStateFromUrl = (): Partial<OAuthState> | undefined => {
  if (windowIso.isSsr) return undefined;
  const oauthStateStr = new URL(windowIso.location.href).searchParams.get(OAUTH_STATE_PARAM_NAME);
  if (!oauthStateStr) return undefined;
  try {
    const oauthState = JSON.parse(oauthStateStr);
    return oauthState && typeof oauthState === 'object' ? oauthState : undefined;
  } catch (e) {
    return undefined;
  }
}

/** Project that an authorization, which we are just returning from, was started for */
export const getOAuthProjectIdFromUrl = (): string | undefined => {
  const projectId = getOAuthStateFromUrl()?.projectId;
  return typeof projectId === 'string' ? projectId : undefined;
}
export class OAuthFlow {
  props: OAuthFlowProps;

  constructor(props: OAuthFlowProps) {
    this.props = props;
  }

  openForAccount(providerType: 'google' | 'github' | 'bathtub', openTarget: 'window' | 'self', extraData?: string) {
    var provider: OAuthProvider;
    switch (providerType) {
      case 'google':
        provider = {
          clientId: isProd() ? '789180657123-biqq6mkgvrkirava961ujkacni5qebuf.apps.googleusercontent.com' : 'google-client-id',
          authorizeUrl: 'https://accounts.google.com/o/oauth2/v2/auth',
          scope: 'profile email',
        };
        break;
      case 'github':
        provider = {
          clientId: isProd() ? '2c6e8437eaa489e69c38' : 'github-client-id',
          authorizeUrl: 'https://github.com/login/oauth/authorize',
          scope: 'user:email',
        };
        break;
      case 'bathtub':
        provider = {
          clientId: 'bathtub',
          authorizeUrl: `${windowIso.location.protocol}//${windowIso.location.host}/bathtub/authorize`,
          scope: 'name email',
        };
        break;
      default:
        return;
    }
    this.open(provider, openTarget, extraData);
  }

  openForGitHubApp() {
    this.open(getGitHubAppProvider(), 'self');
  }

  openForGitHubAppInstall() {
    if (windowIso.isSsr) return;

    const oauthStateStr = this.setState(getGitHubAppProvider());

    windowIso.location.href = `https://github.com/apps/${encodeURIComponent(getGitHubApp().name || '')}?`
      + `${OAUTH_STATE_PARAM_NAME}=${oauthStateStr}`;
  }

  /**
   * Open GitLab OAuth authorization for the configured instance, gitlab.com by default
   */
  openForGitLab() {
    this.open(getGitLabProvider(), 'self', getGitLabConfig().instanceUrl);
  }

  /**
   * Open GitLab OAuth authorization for a self-hosted GitLab instance
   * @param gitlabInstanceUrl The base URL of the GitLab instance (e.g., https://gitlab.mycompany.com)
   * @param clientId The OAuth application client ID configured on the GitLab instance
   */
  openForSelfHostedGitLab(gitlabInstanceUrl: string, clientId: string) {
    const provider: OAuthProvider = {
      clientId,
      authorizeUrl: `${gitlabInstanceUrl.replace(/\/$/, '')}/oauth/authorize`,
      scope: 'api read_user',
    };
    this.open(provider, 'self', gitlabInstanceUrl);
  }

  /**
   * Open Jira OAuth authorization for Atlassian Cloud
   */
  openForJira() {
    this.open(JiraProvider, 'self');
  }

  /**
   * Open Slack OAuth authorization
   */
  openForSlack() {
    this.open(SlackProvider, 'self');
  }

  /** Returns false if the provider is misconfigured and nothing was opened */
  open(provider: OAuthProvider, openTarget: 'window' | 'self', extraData?: string): boolean {
    if (windowIso.isSsr) return false;
    if (!safeWebUrl(`${provider.authorizeUrl}?`)) return false;

    const oauthStateStr = this.setState(provider, extraData);

    const link = `${provider.authorizeUrl}?`
      + `response_type=code`
      + `&client_id=${provider.clientId}`
      + `&redirect_uri=${windowIso.location.protocol}//${windowIso.location.host}${this.props.redirectPath}`
      + (provider.scope ? `&scope=${encodeURIComponent(provider.scope)}` : '')
      + `&${OAUTH_STATE_PARAM_NAME}=${oauthStateStr}`;

    if (openTarget === 'window') {
      windowIso.open(link,
        `width=${windowIso.document.documentElement.clientWidth * 0.9}`
        + `,height=${windowIso.document.documentElement.clientHeight * 0.9}`);
    } else {
      windowIso.location.href = link;
    }
    return true;
  }

  /**
   * Continue in a popup, which starts the flow itself since it cannot see what an embedded page stored.
   * Returns false if the provider is misconfigured and nothing was opened.
   */
  openFromFrame(provider: OAuthProvider & { oauthId: string }): boolean {
    if (windowIso.isSsr) return false;
    if (!safeWebUrl(`${provider.authorizeUrl}?`)) return false;
    windowIso.open(`${windowIso.location.origin}${this.props.redirectPath}?${OAUTH_START_PARAM_NAME}=${encodeURIComponent(provider.oauthId)}`);
    return true;
  }

  setState(provider: OAuthProvider, extraData?: string): string {
    const oauthCsrfToken = randomUuid();
    const oauthState: OAuthState = {
      csrf: oauthCsrfToken,
      cid: provider.clientId,
      accountType: this.props.accountType,
      extraData,
      ...(this.props.projectId ? { projectId: this.props.projectId } : {}),
    };
    const oauthStateStr = encodeURIComponent(JSON.stringify(oauthState));
    // Use sessionStorage for CSRF tokens (more secure, per-tab isolation)
    try {
      sessionStorage.setItem(`${OAUTH_CSRF_SESSIONSTORAGE_KEY_PREFIX}-${provider.clientId}`, oauthCsrfToken);
    } catch (e) {
      console.log("Failed to store oauth state", e);
    }
    return oauthStateStr;
  }

  /** Whether the project was switched since, such as in another tab, or is no longer accessible */
  isResultForAnotherProject(): boolean {
    const oauthState = getOAuthStateFromUrl();
    return !!this.props.projectId
      && oauthState?.accountType === this.props.accountType
      && !!oauthState.projectId
      && oauthState.projectId !== this.props.projectId;
  }

  checkResult(): OAuthToken | undefined {
    if (windowIso.isSsr) return undefined;
    const params = new URL(windowIso.location.href).searchParams;
    const oauthCode = params.get(OAUTH_CODE_PARAM_NAME);
    const oauthStateStr = params.get(OAUTH_STATE_PARAM_NAME);
    if (!oauthStateStr || !oauthCode) {
      return undefined;
    }

    var oauthState: OAuthState | undefined;
    try {
      const oauthStateCandidate = JSON.parse(oauthStateStr);
      if (oauthStateCandidate
        && typeof oauthStateCandidate === 'object'
        && oauthStateCandidate.accountType
        && typeof oauthStateCandidate.accountType === 'string'
        && oauthStateCandidate.csrf
        && typeof oauthStateCandidate.csrf === 'string'
        && oauthStateCandidate.cid
        && typeof oauthStateCandidate.cid === 'string') {
        oauthState = oauthStateCandidate;
      } else {
        console.log("Invalid oauth state format", oauthStateCandidate);
      }
    } catch (e) {
      oauthState = undefined;
      console.log("Failed to parse oauth state", oauthStateStr, e);
    }
    if (!oauthState) return undefined;
    if (oauthState.accountType !== this.props.accountType) {
      console.log("Account type mismatch", oauthState.accountType, this.props.accountType)
      return undefined;
    }
    if (this.isResultForAnotherProject()) return undefined;

    const storageKey = `${OAUTH_CSRF_SESSIONSTORAGE_KEY_PREFIX}-${oauthState.cid}`;
    var oauthCsrfExpected: string | null = null;
    try {
      oauthCsrfExpected = sessionStorage.getItem(storageKey);
    } catch (e) {
      console.log("Failed to read oauth state", e);
    }
    if (oauthCsrfExpected !== oauthState?.csrf) {
      console.log("CSRF mismatch", oauthCsrfExpected, oauthState?.csrf);
      return undefined;
    }
    // Clean up CSRF token after successful validation
    sessionStorage.removeItem(storageKey);

    const oAuthToken: OAuthToken = {
      id: oauthState.cid,
      code: oauthCode,
      extraData: oauthState.extraData,
    }

    return oAuthToken;
  }

  /** @param isAwaiting whether it is still worth checking when the user returns to an embedded page */
  listenForSuccess(onSuccess: () => void, isAwaiting?: () => boolean): Unsubscribe {
    if (windowIso.isSsr) return () => { };

    // This is one of those funny JS cases where you can have a circular reference of variables (listener and unsubscribe)
    const listener = (ev: StorageEvent) => {
      if (ev.key !== (`${SUCCESS_LOCALSTORAGE_EVENT_KEY_PREFIX}-${this.props.accountType}-${windowIso.location.host}`)) return;
      onSuccess();
      unsubscribe?.();
    }
    // An embedded page does not receive the above from its popup
    const messageListener = (ev: MessageEvent) => {
      if (windowIso.isSsr
        || ev.origin !== windowIso.location.origin
        || ev.data?.type !== SUCCESS_LOCALSTORAGE_EVENT_KEY_PREFIX
        || ev.data?.accountType !== this.props.accountType) return;
      onSuccess();
      unsubscribe?.();
    }
    // Some providers cut the connection between the popup and its opener, check again once the user is back
    const visibilityListener = () => {
      if (!windowIso.isSsr && windowIso.document.visibilityState === 'visible' && isAwaiting?.()) onSuccess();
    }
    const unsubscribe = () => {
      if (windowIso.isSsr) return;
      windowIso.removeEventListener('storage', listener);
      windowIso.removeEventListener('message', messageListener);
      windowIso.document.removeEventListener('visibilitychange', visibilityListener);
    }

    windowIso.addEventListener('storage', listener);
    if (isFramed()) {
      windowIso.addEventListener('message', messageListener);
      windowIso.document.addEventListener('visibilitychange', visibilityListener);
    }

    return unsubscribe;
  }

  broadcastSuccess() {
    if (windowIso.isSsr) return;
    // Broadcast success to all windows in the browser
    try {
      localStorage.setItem(`${SUCCESS_LOCALSTORAGE_EVENT_KEY_PREFIX}-${this.props.accountType}-${windowIso.location.host}`, '1');
      localStorage.removeItem(`${SUCCESS_LOCALSTORAGE_EVENT_KEY_PREFIX}-${this.props.accountType}-${windowIso.location.host}`);
    } catch (e) {
      console.log("Failed to broadcast login", e);
    }
    windowIso.opener?.postMessage({
      type: SUCCESS_LOCALSTORAGE_EVENT_KEY_PREFIX,
      accountType: this.props.accountType,
    }, windowIso.location.origin);
  }
}

