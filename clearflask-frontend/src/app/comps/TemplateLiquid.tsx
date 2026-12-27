// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
import { NoSsr, Typography } from '@material-ui/core';
import DangerouslySetInnerHtmlWithScriptExecution from 'dangerously-set-html-content';
import React, { Component } from 'react';
import { ReactLiquid } from 'react-liquid';
import { connect } from 'react-redux';
import * as Client from '../../api/client';
import { ReduxState, Status } from '../../api/server';
import { isSharedAccountOrigin } from '../../common/util/accountOrigin';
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
  return !windowIso.isSsr && !isSharedAccountOrigin();
}

const templateAttribute = 'data-custom-template';
const redeclarationMessage = /has already been declared|redeclaration of|Can't create duplicate variable/;
const retriedScripts = new WeakSet<Element>();
/**
 * Inline scripts run again each time the rendered template changes. Top-level const, let and class
 * outlive the replaced elements, so the next run is rejected before its first statement.
 * Such a script is run inside a block, where it gets its own declarations.
 */
const retryRedeclaringScript = (event: ErrorEvent) => {
  const script = document.currentScript;
  if (!script || script.hasAttribute('src') || retriedScripts.has(script)
    || !redeclarationMessage.test(event.message) || !script.closest(`[${templateAttribute}]`)) return;
  event.preventDefault();
  event.stopImmediatePropagation();
  const retry = document.createElement('script');
  Array.from(script.attributes).forEach(({ name, value }) => retry.setAttribute(name, value));
  retry.text = `{\n${script.textContent}\n}`;
  retriedScripts.add(retry);
  script.replaceWith(retry);
};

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
  componentDidMount() {
    // Adding the same listener again has no effect
    if (templateScriptsAllowed()) window.addEventListener('error', retryRedeclaringScript, true);
  }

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
              return (<DangerouslySetInnerHtmlWithScriptExecution allowRerender {...{ [templateAttribute]: '' }} html={renderedTemplate.__html} />);
            }}
          />
        </ErrorBoundary>
      </NoSsr>
    );
  }
}

export default connect<ConnectProps, {}, Props, ReduxState>((state, ownProps) => {
  var page: Client.Page | undefined = undefined;
  if (ownProps.customPageSlug !== undefined && state.conf.status === Status.FULFILLED && state.conf.conf) {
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
