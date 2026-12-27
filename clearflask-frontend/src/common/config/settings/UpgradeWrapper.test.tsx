// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import React from 'react';
import ReactDOM from 'react-dom';
import { act } from 'react-dom/test-utils';
import { Provider } from 'react-redux';
import { MemoryRouter } from 'react-router';
import { createStore } from 'redux';
import * as Admin from '../../../api/admin';
import { Path } from '../configEditor';
import { ProjectOwnerPlanContext } from './ProjectOwnerPlanContext';
import UpgradeWrapper, { Action } from './UpgradeWrapper';

jest.mock('../../../site/dashboard/BillingPage', () => ({
  AddonExtraTeammate: 'extra-teammate', AddonPrivateProjects: 'private-projects', AddonWhitelabel: 'whitelabel',
}));

let container: HTMLDivElement;
beforeEach(() => { container = document.createElement('div'); });
afterEach(() => { act(() => { ReactDOM.unmountComponentAtNode(container); }); });

const isLocked = (basePlanId: string, owner: Admin.ProjectOwnerPlan | undefined, props: { propertyPath?: Path, action?: Action }): boolean => {
  const state = { account: { account: { account: { basePlanId, subscriptionStatus: Admin.SubscriptionStatus.Active } } } };
  act(() => {
    ReactDOM.render(
      <Provider store={createStore(() => state)}>
        <MemoryRouter>
          <ProjectOwnerPlanContext.Provider value={owner}>
            <UpgradeWrapper accountBasePlanId={basePlanId} {...props}>content</UpgradeWrapper>
          </ProjectOwnerPlanContext.Provider>
        </MemoryRouter>
      </Provider>, container);
  });
  return container.textContent !== 'content';
};
const owner = (basePlanId: string, addons = {}): Admin.ProjectOwnerPlan => ({
  basePlanId, addons, subscriptionStatus: Admin.SubscriptionStatus.Active,
});

test('project settings follow plan of the project owner', () => {
  const sso = { propertyPath: ['users', 'onboarding', 'notificationMethods', 'sso'] };
  expect(isLocked('self-host', undefined, sso)).toBe(true);
  expect(isLocked('self-host', owner('selfhost-licensed'), sso)).toBe(false);
  expect(isLocked('teammate-unlimited', owner('growth-monthly'), sso)).toBe(true);
  const whitelabel = { propertyPath: ['style', 'whitelabel', 'poweredBy'] };
  expect(isLocked('cloud-yearly', owner('growth-monthly'), whitelabel)).toBe(true);
  expect(isLocked('growth-monthly', owner('growth-monthly', { whitelabel: 'true' }), whitelabel)).toBe(false);
});

test('API key follows own plan', () => {
  const apiKey = { action: Action.API_KEY };
  expect(isLocked('teammate-unlimited', owner('cloud-yearly'), apiKey)).toBe(true);
  expect(isLocked('self-host', undefined, apiKey)).toBe(true);
  expect(isLocked('cloud-yearly', owner('growth-monthly'), apiKey)).toBe(false);
});
