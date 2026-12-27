// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
import React, { Component } from 'react';
import { connect } from 'react-redux';
import * as Client from '../../api/client';
import { ReduxState, Server, Status } from '../../api/server';
import LogIn from '../comps/LogIn';

interface Props {
  children: React.ReactNode,
  server: Server;
  slug: string;
}
interface ConnectProps {
  onboardBefore?: Client.Onboarding;
  config?: Client.Config;
  loggedInUser?: Client.UserMe;
  isBound: boolean;
}
interface State {
  wasBound?: boolean;
}
class PrivateProjectLogin extends Component<Props & ConnectProps, State> {
  state: State = {};

  static getDerivedStateFromProps(props: Props & ConnectProps, state: State): Partial<State> | null {
    return props.isBound && !state.wasBound ? { wasBound: true } : null;
  }

  render() {
    const visibility = (this.props.onboardBefore?.visibility || this.props.config?.users.onboarding.visibility);
    const isLoaded = !!visibility;
    const isPrivate = visibility !== Client.OnboardingVisibilityEnum.Public;
    const isLoggedIn = !!this.props.loggedInUser;
    const showContent = !isPrivate || isLoggedIn;
    // Until the first bind is done, the visitor may turn out to be signed in. Later ones must not close the login.
    const showLogin = isLoaded && isPrivate && !isLoggedIn && !!this.state.wasBound;

    return (
      <>
        {showContent ? this.props.children : null}
        <LogIn
          key='login'
          actionTitle='Project is private'
          server={this.props.server}
          open={showLogin}
          onLoggedInAndClose={() => this.props.server.dispatch().then(d => d.configAndUserBindSlug({
            slug: this.props.slug,
            userBind: {},
          }))}
        />
      </>
    );
  }
}

export default connect<ConnectProps, {}, Props, ReduxState>((state: ReduxState, ownProps: Props) => {
  return {
    loggedInUser: state.users.loggedIn.user,
    isBound: state.users.loggedIn.status === Status.FULFILLED || state.users.loggedIn.status === Status.REJECTED,
    onboardBefore: state.conf.onboardBefore,
    config: state.conf.conf,
  };
})(PrivateProjectLogin);
