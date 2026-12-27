// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
import React, { useEffect, useState } from 'react';
import { connect } from 'react-redux';
import { ReduxState } from '../api/server';
import ServerAdmin from '../api/serverAdmin';
import { trackingIsConsented, trackingSubscribeConsent } from '../common/util/trackingDelay';
import IntercomWrapper, { IntercomWrapperConnectProps } from './IntercomWrapper';

const IntercomWrapperCustomerConnected = connect<IntercomWrapperConnectProps, {}, { isConsented: boolean }, ReduxState>((state, ownProps) => {

  const appId = state.conf.conf?.integrations.intercom?.appId;
  if (!appId) {
    return { dontUseThisComponentDirectly: true };
  }

  if (!ownProps.isConsented) {
    return { dontUseThisComponentDirectly: true, disabled: true };
  }

  // Just don't show intercom to super admins (that's me!)
  if (ServerAdmin.get().isSuperAdminLoggedIn()) {
    return { dontUseThisComponentDirectly: true, disabled: true };
  }

  const userMe = state.users.loggedIn.user;
  const userData = (!!userMe?.intercomIdentity && !!userMe.email) ? {
    user_hash: userMe.intercomIdentity,
    email: userMe.email,
    ...(userMe.name ? { name: userMe.name } : {}),
  } : undefined;

  const connectProps: IntercomWrapperConnectProps = {
    appId,
    userData,
    dontUseThisComponentDirectly: true,
  };
  return connectProps;
}, null, null, { forwardRef: true })(IntercomWrapper);

export default function IntercomWrapperCustomer() {
  const [isConsented, setIsConsented] = useState(!!trackingIsConsented());
  useEffect(() => {
    const update = () => setIsConsented(!!trackingIsConsented());
    update();
    return trackingSubscribeConsent(update);
  }, []);
  return (<IntercomWrapperCustomerConnected isConsented={isConsented} />);
}
