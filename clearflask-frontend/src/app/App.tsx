// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
import { History, Location } from 'history';
import React, { Component, useEffect } from 'react';
import { useTranslation } from 'react-i18next';
import { Provider } from 'react-redux';
import { match } from 'react-router';
import { Route } from 'react-router-dom';
import { Server, StateSettings, Status } from '../api/server';
import ServerMock from '../api/serverMock';
import MyLoadingBar from '../common/MyLoadingBar';
import WebNotification, { Status as WebNotificationStatus } from '../common/notification/webNotification';
import { isSelfHostLike, Environment, detectEnv } from '../common/util/detectEnv';
import { IframeBroadcastPathname } from '../common/util/iframeUrlSync';
import { getOAuthStartId, OAuthFlow } from '../common/util/oauthUtil';
import { escapeRoutePath, RedirectIso, RouteWithStatus } from '../common/util/routerUtil';
import randomUuid from '../common/util/uuid';
import { takeUrlToken } from '../common/util/urlSecrets';
import windowIso from '../common/windowIso';
import { ProjectForcedLanguageDetection } from '../i18n';
import IntercomWrapperCustomer from '../site/IntercomWrapperCustomer';
import { SentryIdentifyUser } from '../site/SentryIdentify';
import AccountPage from './AccountPage';
import AppDynamicPage from './AppDynamicPage';
import AppThemeProvider from './AppThemeProvider';
import BasePage from './BasePage';
import ErrorPage from './ErrorPage';
import Header from './Header';
import SetAppFavicon from './SetAppFavicon';
import SsoSuccessPage from './SsoSuccessPage';
import PostPage from './comps/PostPage';
import UserPage from './comps/UserPage';
import AnimatedPageSwitch from './utils/AnimatedRoutes';
import CaptchaChallenger from './utils/CaptchaChallenger';
import { CookieConsenter } from './utils/CookieConsenter';
import { getMovedPageUrl } from './utils/movedPage';
import CustomerExternalTrackers from './utils/CustomerExternalTrackers';
import Loading from './utils/Loading';
import PrivateProjectLogin from './utils/PrivateProjectLogin';
import PushNotificationListener from './utils/PushNotificationListener';
import ServerErrorNotifier from './utils/ServerErrorNotifier';

/** If changed, also change in NotificationServiceImpl.java */
export const AUTH_TOKEN_PARAM_NAME = 'authToken';
/** If changed, also change in NotificationServiceImpl.java */
export const SSO_TOKEN_PARAM_NAME = 'token';
/** If changed, also change it wherever it is in Java */
export const EMAIL_VERIFY_TOKEN_PARAM_NAME = 'token';

interface Props {
  slug: string;
  serverOverride?: Server;
  supressCssBaseline?: boolean;
  isInsideContainer?: boolean;
  settings?: StateSettings;
  // Router matching
  match: match;
  history: History;
  location: Location;
}
export const AppRoot = ({ isInsideContainer, ...props }: React.HTMLAttributes<HTMLDivElement> & { isInsideContainer?: boolean }) => {
  const { i18n } = useTranslation();
  const dir = i18n.dir();
  // Menus and popovers are attached to the body
  useEffect(() => {
    if (isInsideContainer || windowIso.isSsr) return;
    const root = windowIso.document.documentElement;
    root.dir = dir;
    return () => root.removeAttribute('dir');
  }, [dir, isInsideContainer]);
  return <div dir={dir} {...props} />;
};

class App extends Component<Props> {
  readonly uniqId = randomUuid();
  readonly server: Server;

  constructor(props) {
    super(props);

    this.server = this.getOrCreateServer();

    const storeState = this.server.getStore().getState();
    const hasConfig = storeState.conf.status !== undefined;
    if (windowIso.isSsr) {
      if (!hasConfig) {
        windowIso.awaitPromises.push(this.initSsr());
      }
    } else {
      this.initCsr().finally(() => {
        // Start render since we received our configuration
        this.forceUpdate();
      });
    }
  }

  getOrCreateServer(): Server {
    var server: Server | undefined;
    if (this.props.serverOverride) {
      server = this.props.serverOverride;
    } else if (detectEnv() === Environment.DEVELOPMENT_FRONTEND) {
      server = new Server(undefined, this.props.settings, ServerMock.get());
    } else {
      server = new Server(undefined, this.props.settings);
    }
    return server;
  }

  async initSsr() {
    const dispatcher = await this.server.dispatch({ ssr: true, ssrStatusPassthrough: true });
    return await dispatcher.configBindSlug({
      slug: this.props.slug,
    });
  }

  async initCsr() {
    const params = new URL(windowIso.location.href).searchParams;
    // Used for links within emails
    const authTokenParam = params.get(AUTH_TOKEN_PARAM_NAME);
    const authToken = takeUrlToken('auth') || authTokenParam;
    // Used for SSO
    const tokenParam = params.get(SSO_TOKEN_PARAM_NAME);
    const token = takeUrlToken('sso') || tokenParam;
    if (tokenParam || authTokenParam) {
      // Clear token from URL for safety
      this.props.history.replace(this.props.location.pathname);
    }
    // Used for OAuth
    const oauthFlow = new OAuthFlow({ accountType: 'user', redirectPath: this.props.settings?.demoSsoOauthRedirect ? '/oauth-demo' : '/oauth' });
    const oauthToken = oauthFlow.checkResult();
    // Used for logging in via web notification permission
    var browserPushToken;
    if (WebNotification.getInstance().getStatus() === WebNotificationStatus.Granted) {
      const subscriptionResult = await WebNotification.getInstance().getPermission();
      if (subscriptionResult?.type === 'success') {
        browserPushToken = subscriptionResult.token;
      }
    }

    var result;
    try {
      if (this.server.getStore().getState().conf.status !== Status.FULFILLED
        // If SSR gets onboardBefore, we still want to retry getting conf ourselves
        || !this.server.getStore().getState().conf.conf) {
        result = await (await this.server.dispatch()).configAndUserBindSlug({
          slug: this.props.slug,
          userBind: {
            ssoToken: token || undefined,
            authToken: authToken || undefined,
            oauthToken: oauthToken || undefined,
            browserPushToken,
          },
        });
      } else {
        result = await (await this.server.dispatch()).userBindSlug({
          slug: this.props.slug,
          userBind: {
            ssoToken: token || undefined,
            authToken: authToken || undefined,
            oauthToken: oauthToken || undefined,
            browserPushToken,
          },
        });
      }
    } catch (err) {
      if (err?.['status'] !== 404) {
        throw err;
      }
    }

    const oauthStartId = getOAuthStartId();
    const { conf, onboardBefore, browserPushPublicKey } = this.server.getStore().getState().conf;
    if (!!result?.user) {
      oauthFlow.broadcastSuccess();
    } else if (!!oauthStartId) {
      const provider = (conf?.users.onboarding || onboardBefore)?.notificationMethods.oauth
        .find(o => o.oauthId === oauthStartId);
      if (!provider || !oauthFlow.open(provider, 'self')) {
        this.props.history.replace(this.props.location.pathname);
      }
    }

    // The dashboard has already set the key for its previews
    if (this.props.isInsideContainer || !browserPushPublicKey) return;
    WebNotification.getInstance().setServerPublicKey(browserPushPublicKey);
    if (!!result?.user?.browserPush) {
      const newBrowserPushToken = await WebNotification.getInstance().renewIfKeyChanged();
      if (newBrowserPushToken) {
        await (await this.server.dispatch()).userUpdate({
          projectId: this.server.getProjectId(),
          userId: result.user.userId,
          userUpdate: { browserPushToken: newBrowserPushToken },
        });
      }
    }
  }

  render() {
    const confStatus = this.server.getStore().getState().conf.status;
    if (!confStatus || confStatus === Status.PENDING) {
      return (<Loading />);
    } else if (confStatus === Status.REJECTED) {
      if (isSelfHostLike()) {
        return (
          <RedirectIso to='/dashboard' />
        );
      }
      return (
        <ErrorPage msg={this.server.getStore().getState().conf.rejectionMessage || 'Failed to load'} />
      );
    }

    const projectId = this.server.getProjectId();
    const appRootId = `appRoot-${projectId}-${this.uniqId}`;

    return (
      <Provider store={this.server.getStore()}>
        {!this.props.isInsideContainer && (<SetAppFavicon />)}
        {/* An embedded preview shares the language with the dashboard */}
        {!this.props.isInsideContainer && (<ProjectForcedLanguageDetection />)}
        <SentryIdentifyUser />
        <IframeBroadcastPathname />
        <AppThemeProvider
          appRootId={appRootId}
          seed={projectId}
          isInsideContainer={this.props.isInsideContainer}
          supressCssBaseline={this.props.supressCssBaseline}
          containerStyle={theme => ({
            flexGrow: 1,
            display: 'flex',
            flexDirection: 'column',
            overflowY: this.props.settings?.demoScrollY ? 'scroll' : undefined,
          })}
        >
          {/* An embedded preview shares the page with the dashboard, where the project's third-party scripts do not belong */}
          {!this.props.isInsideContainer && (<CookieConsenter />)}
          <PushNotificationListener server={this.server} />
          <ServerErrorNotifier />
          <CaptchaChallenger />
          <AppRoot
            key={appRootId}
            id={appRootId}
            isInsideContainer={this.props.isInsideContainer}
            style={{
              flexGrow: 1,
              display: 'flex',
              flexDirection: 'column',
              height: '100%',
              width: '100%',
              ...(this.props.isInsideContainer ? {
                position: 'relative',
              } : {}),
            }}
          >
            <PrivateProjectLogin server={this.server} slug={this.props.slug}>
              <MyLoadingBar />
              {!this.props.isInsideContainer && (<CustomerExternalTrackers />)}
              {!this.props.isInsideContainer && (<IntercomWrapperCustomer />)}
              <Route key='header' path='/:page?' render={props => (
                this.props.settings?.forceEmbed
                || ['embed', 'sso', 'oauth'].includes(props.match.params['page']))
                ? null
                : (
                  <Header
                    pageSlug={props.match.params['page'] || ''}
                    server={this.server}
                    pageChanged={this.pageChanged.bind(this)}
                  />
                )} />
              <AnimatedPageSwitch
                key='app-switch'
                render={(pageSlug: string) => (
                  <Route exact key={pageSlug} path={`/:embed(embed)?/${escapeRoutePath(pageSlug)}`} render={props => (
                    <BasePage
                      showFooter={!this.props.settings?.forceEmbed && !props.match.params['embed']}
                      customPageSlug={pageSlug}
                      isFrontPage={!this.props.settings?.forceEmbed && !props.match.params['embed'] && !pageSlug}
                      pageSlug={pageSlug}
                    >
                      <AppDynamicPage
                        pageSlug={pageSlug}
                        server={this.server}
                      />
                    </BasePage>
                  )} />
                )}
                notFoundRoute={(
                  <Route render={props => getMovedPageUrl(props.location) ? (
                    <RedirectIso to={getMovedPageUrl(props.location)!} />
                  ) : (
                    <RouteWithStatus httpCode={404} >
                      <BasePage
                        pageTitle='Page not found'
                        showFooter
                      >
                        <ErrorPage pageNotFound />
                      </BasePage>
                    </RouteWithStatus>
                  )} />
                )}
              >
                <Route key='user' path='/:embed(embed)?/user/:userId?' render={props => (
                  <BasePage suppressPageTitle showFooter={!this.props.settings?.forceEmbed && !props.match.params['embed']}>
                    <UserPage server={this.server} userId={props.match.params.userId} />
                  </BasePage>
                )} />
                <Route key='account' path='/:embed(embed)?/account' render={props => (
                  <BasePage pageTitle='Account' showFooter={!this.props.settings?.forceEmbed && !props.match.params['embed']}>
                    <AccountPage server={this.server} />
                  </BasePage>
                )} />
                <Route key='sso-oauth' path='/:type(sso|oauth)' render={props => (
                  <BasePage
                    pageTitle={props.match.params['type'] === 'sso' ? 'Single Sign-On' : 'OAuth'}
                    showFooter={!this.props.settings?.forceEmbed && !props.match.params['embed']}>
                    <SsoSuccessPage type={props.match.params['type']} />
                  </BasePage>
                )} />
                <Route key='post' path='/:embed(embed)?/post/:postId' render={props => (
                  <BasePage suppressPageTitle showFooter={!this.props.settings?.forceEmbed && !props.match.params['embed']}>
                    <PostPage
                      key={'postpage=' + props.match.params['postId']}
                      postId={props.match.params['postId'] || ''}
                      server={this.server}
                    />
                  </BasePage>
                )} />
              </AnimatedPageSwitch>
            </PrivateProjectLogin>
          </AppRoot>
        </AppThemeProvider>
      </Provider>
    );
  }

  pageChanged(pageUrlName: string): void {
    this.props.history.push(`${this.props.match.url}${pageUrlName}`);
  }
}

export default App;
