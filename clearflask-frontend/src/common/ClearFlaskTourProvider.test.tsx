// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import React from 'react';
import ReactDOM from 'react-dom';
import { act } from 'react-dom/test-utils';
import { Provider } from 'react-redux';
import { createStore } from 'redux';
import * as Admin from '../api/admin';
import ClearFlaskTourProvider from './ClearFlaskTourProvider';
import { TourContext, TourDefinitionGuideState } from './tour';
import { isSelfHostLike } from './util/detectEnv';

jest.mock('../api/serverAdmin', () => ({ __esModule: true, default: { get: jest.fn() } }));
jest.mock('./config/settings/UpgradeWrapper', () => ({ TeammatePlanId: 'teammate-unlimited' }));
jest.mock('./util/detectEnv', () => ({ ...jest.requireActual('./util/detectEnv'), isSelfHostLike: jest.fn() }));

const paymentGuide = (account: object, billing: object = {}, isSelfHost: boolean = false) => {
  (isSelfHostLike as jest.Mock).mockReturnValue(isSelfHost);
  const state = { account: { account: { account: { basePlanId: 'cloud-monthly2', ...account } }, billing } };
  const container = document.createElement('div');
  let guide;
  act(() => {
    ReactDOM.render((
      <Provider store={createStore(() => state)}>
        <ClearFlaskTourProvider>
          <TourContext.Consumer>{value => { guide = value?.tour.guides['add-payment']; return null; }}</TourContext.Consumer>
        </ClearFlaskTourProvider>
      </Provider>
    ), container);
  });
  act(() => { ReactDOM.unmountComponentAtNode(container); });
  return guide as any;
};

test('payment guide is open during a trial without a card and can be skipped', () => {
  const guide = paymentGuide({ subscriptionStatus: Admin.SubscriptionStatus.ActiveTrial });
  expect(guide.state).toBe(TourDefinitionGuideState.Available);
  expect(guide.disableSkip).toBeFalsy();
  expect(paymentGuide({ subscriptionStatus: Admin.SubscriptionStatus.ActiveTrial, attrs: { 'guide-state-add-payment': 'skipped' } }).state)
    .toBe(TourDefinitionGuideState.Skipped);
});

test('payment guide is completed by a card or a paid subscription', () => {
  expect(paymentGuide({ subscriptionStatus: Admin.SubscriptionStatus.ActiveTrial }, { billing: { payment: {} } }).state).toBe(TourDefinitionGuideState.Completed);
  expect(paymentGuide({ subscriptionStatus: Admin.SubscriptionStatus.Active }).state).toBe(TourDefinitionGuideState.Completed);
});

test('payment guide is absent where nobody pays', () => {
  expect(paymentGuide({ subscriptionStatus: Admin.SubscriptionStatus.ActiveTrial }, {}, true)).toBeUndefined();
  expect(paymentGuide({ subscriptionStatus: Admin.SubscriptionStatus.Active, basePlanId: 'teammate-unlimited' })).toBeUndefined();
});
