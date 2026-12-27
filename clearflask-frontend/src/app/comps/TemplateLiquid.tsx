// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
import { NoSsr, Typography } from '@material-ui/core';
import DangerouslySetInnerHtmlWithScriptExecution from 'dangerously-set-html-content';
import React, { Component } from 'react';
import { ReactLiquid } from 'react-liquid';
import { connect } from 'react-redux';
import * as Client from '../../api/client';
import { ReduxState, Status } from '../../api/server';
import { isProd, isSelfHostLike } from '../../common/util/detectEnv';
import ErrorBoundary from '../../common/util/ErrorBoundary';
import { getProjectLink } from '../../common/util/projectUtil';
import windowIso from '../../common/windowIso';

/**
 * Custom templates are allowed to contain arbitrary JS, but only on the project's own origin
 * (its subdomain or custom domain) where the JS can reach nothing beyond that project's
 * user session.
 *
 * The dashboard on the parent domain renders the very same templates in its live preview
 * while holding the account (and possibly super-admin "Login As") session. Any project admin
 * or invited collaborator could otherwise plant JS that runs against every other admin who
 * opens the dashboard. Sanitizing the output is not enough, since a template can run JS while the
 * Liquid engine evaluates it, so there templates are not evaluated at all.
 *
 * Self-host serves dashboard and portal from one origin by design, so it keeps executing.
 */
export function templateScriptsAllowed(): boolean {
  if (windowIso.isSsr) return false;
  if (isSelfHostLike()) return true;
  // Same parent-domain detection as Main.tsx so the dev server on localhost behaves like the dashboard
  const isParentDomain = windowIso.location.hostname === windowIso.parentDomain
    || (!isProd() && windowIso.location.hostname === 'localhost');
  return !isParentDomain;
}

interface Props {
  template: string;
  customPageSlug?: string;
}
interface ConnectProps {
  configver?: string;
  config?: Client.Config;
  page?: Client.Page;
  loggedInUser?: Client.UserMe;
  state: ReduxState;
}
class TemplateLiquid extends Component<Props & ConnectProps> {
  render() {
    if (!templateScriptsAllowed()) {
      return (
        <NoSsr>
          <Typography variant='body2' color='textSecondary' component='div' style={{ padding: 16 }}>
            Custom template is not shown in preview.
            {!!this.props.config && (
              <>
                &nbsp;<a href={getProjectLink(this.props.config)} target='_blank' rel='noreferrer noopener'>Open portal</a>
              </>
            )}
          </Typography>
        </NoSsr>
      );
    }
    return (
      <NoSsr>
        <ErrorBoundary hideOnError>
          <ReactLiquid
            template={this.props.template}
            data={{
              config: this.props.config,
              page: this.props.page,
              loggedInUser: this.props.loggedInUser,
              core: this.props.state,
            }}
            render={(renderedTemplate) => {
              if (!renderedTemplate?.__html) return null;
              return (<DangerouslySetInnerHtmlWithScriptExecution html={renderedTemplate.__html} />);
            }}
          />
        </ErrorBoundary>
      </NoSsr>
    );
  }
}

export default connect<ConnectProps, {}, Props, ReduxState>((state, ownProps) => {
  var page: Client.Page | undefined = undefined;
  if (ownProps.customPageSlug && state.conf.status === Status.FULFILLED && state.conf.conf) {
    const pages = state.conf.conf.layout.pages;
    page = pages.find(p => p.slug === ownProps.customPageSlug);
    if (!page && pages.length > 0) {
      page = pages[0];
    }
  }
  const connectProps: ConnectProps = {
    configver: state.conf.ver, // force rerender on config change
    config: state.conf.conf,
    page: page,
    loggedInUser: state.users.loggedIn.user,
    state: state,
  };
  return connectProps;
}, null, null, { forwardRef: true })(TemplateLiquid);
