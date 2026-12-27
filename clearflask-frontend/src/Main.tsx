// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
import loadable from '@loadable/component';
import { createMuiTheme, NoSsr, Theme } from '@material-ui/core';
import CssBaseline from '@material-ui/core/CssBaseline';
import { MuiThemeProvider, StylesProvider } from '@material-ui/core/styles';
import { ErrorBoundary } from '@sentry/react';
import i18n from 'i18next';
import { SnackbarProvider } from 'notistack';
import React, { Component } from 'react';
import ReactGA from 'react-ga';
import ReactGA4 from 'react-ga4';
import { I18nextProvider } from 'react-i18next';
import LinkedInTag from 'react-linkedin-insight';
import { Provider } from 'react-redux';
import { StaticRouterContext } from 'react-router';
import { BrowserRouter, Route, StaticRouter, Switch } from 'react-router-dom';
import ServerAdmin from './api/serverAdmin';
import { ComponentPropsOverrides } from './app/AppThemeProvider';
import CaptchaChallenger from './app/utils/CaptchaChallenger';
import EnvironmentNotifier from './app/utils/EnvironmentNotifier';
import Loading from './app/utils/Loading';
import MuiSnackbarProvider from './app/utils/MuiSnackbarProvider';
import ServerErrorNotifier from './app/utils/ServerErrorNotifier';
import { failedModule, reloadForNewChunks } from './common/chunkLoadFailure';
import { closeLoadingScreen } from './common/loadingScreen';
import { isSelfHostLike, isProd } from './common/util/detectEnv';
import { vh } from './common/util/screenUtil';
import ScrollAnchor from './common/util/ScrollAnchor';
import { SetTitle } from './common/util/titleUtil';
import { trackingBlock, trackingImplicitConsent } from './common/util/trackingDelay';
import windowIso from './common/windowIso';
import { CrowdInInlineEditing } from './LanguageSelect';
import ChatwootWrapperMain from './site/ChatwootWrapperMain';
import HotjarWrapperMain from './site/HotjarWrapperMain';
import { SentryIdentifyAccount } from './site/SentryIdentify';

const notistackRef = React.createRef<SnackbarProvider>();
export const resolveDefault = imported => imported.default;
export const importSuccess = i => {
  closeLoadingScreen();
  return i;
};
export const importFailed = e => {
  console.log('import failed', e);
  notistackRef.current?.enqueueSnackbar('Failed to load: ' + e, {
    variant: 'error',
    preventDuplicate: true,
    persist: true,
  });
  closeLoadingScreen();
  return failedModule;
};
/** Only for whole pages, reloading for a part of one would lose what the visitor has typed. */
export const importPageFailed = e => reloadForNewChunks()
  ? new Promise<any>(() => { })
  : importFailed(e);
const App = loadable(() => import(/* webpackChunkName: "app", webpackPreload: true */'./app/App').then(importSuccess).catch(importPageFailed), {
  fallback: (<Loading />),
});
const Dashboard = loadable(() => import(/* webpackChunkName: "dashboard" */'./site/Dashboard').then(importSuccess).catch(importPageFailed), {
  fallback: (<Loading />),
});
const Site = loadable(() => import(/* webpackChunkName: "site" */'./site/Site').then(importSuccess).catch(importPageFailed), {
  fallback: (<Loading />),
});
const Invoice = loadable(() => import(/* webpackChunkName: "invoice" */'./site/InvoicePage').then(importSuccess).catch(importPageFailed), {
  fallback: (<Loading />),
});
const PostStatus = loadable(() => import(/* webpackChunkName: "postStatus" */'./app/PostStatus').then(importSuccess).catch(importPageFailed), {
  fallback: (<Loading />),
});
const EmailVerificationPage = loadable(() => import(/* webpackChunkName: "email-verification" */'./site/EmailVerificationPage').then(importSuccess).catch(importPageFailed), {
  fallback: (<Loading />),
});
const AccountEnterPage = loadable(() => import(/* webpackChunkName: "AccountEnterPage", webpackPreload: true */'./site/AccountEnterPage').then(importSuccess).catch(importPageFailed), {
  fallback: (<Loading />),
});
const BathtubOauthProvider = loadable(() => import(/* webpackChunkName: "BathtubOauthProvider" */'./common/BathtubOauthProvider').then(importSuccess).catch(importPageFailed), {
  fallback: (<Loading />),
});
const DemoOnboardingLogin = loadable(() => import(/* webpackChunkName: "DemoOnboardingLogin" */'./app/DemoOnboardingLogin').then(importSuccess).catch(importPageFailed), {
  fallback: (<Loading />),
});
const ApiDocs = loadable(() => import(/* webpackChunkName: "ApiDocs" */'./ApiDocs').then(importSuccess).catch(importPageFailed), {
  fallback: (<Loading />),
});

interface Props {
  i18n: typeof i18n;
  ssrLocation?: string;
  ssrStaticRouterContext?: StaticRouterContext;
}

class Main extends Component<Props> {
  readonly theme: Theme;
  customerTrackerPresent: boolean = false;

  constructor(props) {
    super(props);

    this.theme = createMuiTheme({
      palette: {
        // type: 'dark',
        background: {
          // This is a very contested line, whether to have this white or transparent...
          // Transparent is useful in PostStatus that allows transparency through an IFrame
          // Everywhere else, it's more useful to have a solid color in order to cover up shadows and other things.
          default: windowIso.location?.pathname.startsWith('/embed-status')
            ? 'rgba(255,255,255,0)'
            : '#fff',
          paper: '#fff',
        },
        primary: {
          main: '#218774',
        },
        secondary: {
          main: '#2dbaa1',
        },
      },
      typography: {
        /* If changed, change in index.html, AppThemeProvider.tsx */
        fontFamily: 'Inter, -apple-system-body, BlinkMacSystemFont, SFUI, HelveticaNeue, Helvetica, Arial, sans-serif',
        fontSize: 14,
      },
      overrides: {
        MuiAppBar: {
          colorDefault: {
            backgroundColor: '#fff',
          },
        },
      },
      props: {
        ...ComponentPropsOverrides,
      },
      vh,
    });

    // ClearFlask's own analytics, never load them on someone else's installation
    !isSelfHostLike() && trackingBlock(() => {
      try {
        ReactGA4.initialize('G-5YG6HJ8X98');

        // TODO Remove after July 1, 2023
        ReactGA.initialize('UA-127162051-3');
        ReactGA.set({
          anonymizeIp: true,
          forceSSL: true,
        });
        ReactGA.pageview(windowIso.location.pathname);

        LinkedInTag.init('3564876', 'dc', false);
      } catch (e) {
      }
    });
  }

  render() {
    const Router = (windowIso.isSsr ? StaticRouter : BrowserRouter) as React.ElementType;

    // Canonicalize our own www to the bare domain, preserving the path. A project
    // may legitimately use a custom domain starting with www. This runs
    // outside the Router below, so it cannot use react-router components; and
    // the target is a different origin, which react-router cannot navigate to
    // anyway. Drive the redirect through the SSR context / the browser directly.
    if (windowIso.location.hostname === `www.${windowIso.parentDomain}`) {
      const target = windowIso.location.origin.replace('//www.', '//')
        + windowIso.location.pathname
        + windowIso.location.search;
      if (windowIso.isSsr) {
        windowIso.staticRouterContext.statusCode = 301;
        windowIso.staticRouterContext.url = target;
      } else {
        windowIso.location.replace(target);
      }
      return null;
    }

    const isSelfHost = isSelfHostLike();
    const isParentDomain = windowIso.location.hostname === windowIso.parentDomain
      || (!isProd() && windowIso.location.hostname === 'localhost');

    const showSite = isParentDomain && !isSelfHost;
    const showProject = !showSite;
    const showDashboard = isParentDomain || isSelfHost;

    // Portal pages ask for consent according to their project, see CookieConsenter
    if (showSite) {
      trackingImplicitConsent();
    }

    return (
      <ErrorBoundary showDialog>
        <React.StrictMode>
          <I18nextProvider i18n={this.props.i18n}>
            <StylesProvider injectFirst>
              <MuiThemeProvider theme={this.theme}>
                <MuiSnackbarProvider notistackRef={notistackRef}>
                  <CssBaseline />
                  <ServerErrorNotifier />
                  <CaptchaChallenger />
                  <RemoveSsrCss />
                  <CrowdInInlineEditing />
                  <div style={{
                    minHeight: windowIso.isSsr ? undefined : this.theme.vh(100),
                    display: 'flex',
                    flexDirection: 'column',
                    background: this.theme.palette.background.default,
                  }}>
                    <Router
                      {...(windowIso.isSsr ? {
                        location: this.props.ssrLocation,
                        context: this.props.ssrStaticRouterContext,
                      } : {})}
                    >
                      <ScrollAnchor scrollOnNavigate />
                      <Route path="/" render={routeProps => {
                        !isSelfHostLike() && trackingBlock(() => {
                          ReactGA.set({ page: routeProps.location.pathname });
                          ReactGA.pageview(routeProps.location.pathname);
                        });
                        return null;
                      }} />
                      <Route render={routeProps => routeProps.location.pathname.startsWith('/embed-status') ? null : (
                        <EnvironmentNotifier key="env-notifier" />
                      )} />
                      <Switch>
                        {[
                          (
                            <Route key="api-docs" path="/api" render={props => (
                              <NoSsr>
                                <Provider store={ServerAdmin.get().getStore()}>
                                  <ApiDocs />
                                </Provider>
                              </NoSsr>
                            )} />
                          ),
                          ...(!isProd() ? [(
                            <Route key="mock-oauth-provider-bathtub" path="/bathtub/authorize" render={props => (
                              <Provider store={ServerAdmin.get().getStore()}>
                                <BathtubOauthProvider />
                              </Provider>
                            )} />
                          )] : []),
                          ...(showDashboard ? [(
                            <Route key="dashboard" path="/dashboard/:path?/:subPath*" render={props => (
                              <Provider store={ServerAdmin.get().getStore()}>
                                {/* Disabled as it consumes too many API calls */}
                                {/*<CastlePageTrack routeProps={props} track="account" />*/}
                                <SentryIdentifyAccount />
                                <SetMaxAge val={0 /* If you want to cache, don't cache if auth is present in URL */} />
                                <NoSsr>
                                  <Dashboard {...props} />
                                </NoSsr>
                                {/* <IntercomWrapperMain suppressBind /> */}
                                {!isSelfHostLike() && (
                                  <ChatwootWrapperMain suppressBind />)}
                                <HotjarWrapperMain />
                              </Provider>
                            )} />
                          ), (
                            <Route key="invoice" path="/invoice/:invoiceId" render={props => (
                              <Provider store={ServerAdmin.get().getStore()}>
                                <SentryIdentifyAccount />
                                <SetMaxAge val={0} />
                                <Invoice invoiceId={props.match.params['invoiceId']} />
                              </Provider>
                            )} />
                          ), (
                            <Route key="verify-email" exact path="/verify-email" render={() => (
                              <Provider store={ServerAdmin.get().getStore()}>
                                <SetMaxAge val={0} />
                                <SetTitle title="Verify email" />
                                <NoSsr><EmailVerificationPage /></NoSsr>
                              </Provider>
                            )} />
                          ), (
                            <Route key="enter" exact path="/:type(login|signup|invitation|coupon|forgot-password|reset-password)/:id?"
                                   render={props => (
                                     <Provider store={ServerAdmin.get().getStore()}>
                                       <SetMaxAge val={0} />
                                       <SetTitle title={props.match.params['type'] === 'login'
                                         ? 'Login'
                                         : (props.match.params['type'] === 'signup'
                                           ? 'Sign up'
                                           : (props.match.params['type'] === 'invitation'
                                             ? 'Invitation'
                                             : (props.match.params['type'] === 'forgot-password'
                                               ? 'Forgot Password'
                                               : (props.match.params['type'] === 'reset-password'
                                                 ? 'Reset Password'
                                                 : 'Coupon'))))} />
                                       <AccountEnterPage
                                         type={props.match.params['type']}
                                         invitationId={props.match.params['type'] === 'invitation' ? props.match.params['id'] : undefined}
                                         couponId={props.match.params['type'] === 'coupon' ? props.match.params['id'] : undefined}
                                       />
                                     </Provider>
                                   )} />
                          )] : []),
                          ...(isSelfHost ? (['sso', 'oauth'] as const).map(type => (
                            <Route key={`${type}-demo`} exact path={`/${type}-demo`} render={() => (
                              <DemoOnboardingLogin type={type} />
                            )} />
                          )) : []),
                          ...(showProject ? [(
                            <Route key="embed-status" path="/embed-status/post/:postId" render={props => (
                              <>
                                <SetMaxAge val={24 * 60 * 60} />
                                <PostStatus
                                  {...props}
                                  postId={props.match.params['postId'] || ''}
                                />
                              </>
                            )} />
                          ), (
                            <Route key="app" path="/" render={props => (
                              <>
                                <SetMaxAge val={60} />
                                <App slug={windowIso.location.hostname} {...props} />
                              </>
                            )} />
                          )] : []),
                          ...(showSite ? [(
                            <Route key="site" path="/" render={props => (
                              <Provider store={ServerAdmin.get().getStore()}>
                                <SentryIdentifyAccount />
                                <SetMaxAge val={24 * 60 * 60} />
                                <Site {...props} />
                                {/* <IntercomWrapperMain /> */}
                                {!isSelfHostLike() && (
                                  <ChatwootWrapperMain />)}
                                <HotjarWrapperMain />
                              </Provider>
                            )} />
                          )] : []),
                        ]}
                      </Switch>
                    </Router>
                  </div>
                </MuiSnackbarProvider>
              </MuiThemeProvider>
            </StylesProvider>
          </I18nextProvider>
        </React.StrictMode>
      </ErrorBoundary>
    );
  }
}

const RemoveSsrCss = () => {
  React.useEffect(() => {
    // useEffect is called after screen is committed, as oppose to componentDidMount
    // The CSR CSS should already be present and SSR CSS can be safely removed
    const ssrJssEl = document.getElementById('ssr-jss');
    ssrJssEl?.parentNode?.removeChild(ssrJssEl);
  }, []);
  return null;
};

const SetMaxAge = (props: { val: number }) => {
  windowIso.isSsr && windowIso.setMaxAge(props.val);
  return null;
};

export default Main;
