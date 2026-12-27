// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
import React from 'react';
import ReactDOM from 'react-dom';
import { act, Simulate } from 'react-dom/test-utils';
import { Provider } from 'react-redux';
import { MemoryRouter } from 'react-router';
import { createStore } from 'redux';
import * as Admin from '../../api/admin';
import { Status } from '../../api/server';
import ServerAdmin from '../../api/serverAdmin';
import { tourSetGuideState } from '../../common/ClearFlaskTourProvider';
import BillingPage from './BillingPage';

jest.mock('../../api/server', () => ({
  __esModule: true,
  Status: { PENDING: 'pending', FULFILLED: 'fulfilled', REJECTED: 'rejected' },
}));
jest.mock('../../api/serverAdmin', () => ({ __esModule: true, default: { get: jest.fn() } }));
const mockIsSelfHostLike = jest.fn();
jest.mock('../../common/util/detectEnv', () => ({
  ...jest.requireActual('../../common/util/detectEnv'),
  isSelfHostLike: () => mockIsSelfHostLike(),
}));
jest.mock('../../app/LoadingPage', () => () => null);
jest.mock('../../app/utils/Loader', () => ({ children }) => <div>{children}</div>);
jest.mock('../../app/utils/TimeAgoI18n', () => () => null);
jest.mock('../../common/ClearFlaskTourProvider', () => ({ tourSetGuideState: jest.fn() }));
jest.mock('../../common/config/settings/UpgradeWrapper', () => ({ PostsMaxCount: {}, TeammatePlanId: 'teammate-unlimited' }));
jest.mock('../../common/tour', () => ({
  TourAnchor: ({ children }) => typeof children === 'function' ? children(() => undefined, false, undefined) : children,
  TourDefinitionGuideState: {},
}));
jest.mock('../../common/StripeCreditCard', () => () => null);
jest.mock('../PricingPlan', () => () => null);
jest.mock('./BillingChangePlanDialog', () => ({ open, onSubmit }) => (
  <button data-open={open} onClick={() => onSubmit('cloud-monthly2')}>Submit plan</button>
));
jest.mock('./ProjectSettings', () => ({
  ProjectSettingsBase: ({ children }) => <div>{children}</div>,
  Section: ({ content, preview }) => <div>{preview}{content}</div>,
}));

let container: HTMLDivElement;
let dispatcher: any;
const flush = async () => { await act(async () => { for (let i = 0; i < 10; i++) await Promise.resolve(); }); };
const button = (label: string): HTMLElement | undefined => Array.from(document.querySelectorAll<HTMLElement>('button, a'))
  .find(element => element.textContent?.trim() === label);
const click = async (label: string) => {
  act(() => { Simulate.click(button(label)!); });
  await flush();
};

const render = (subscriptionStatus: Admin.SubscriptionStatus, billing: object = {}) => {
  const state = {
    account: {
      account: { status: Status.FULFILLED, account: { accountId: 'account', subscriptionStatus } },
      billing: {
        status: Status.FULFILLED,
        billing: {
          plan: { basePlanId: 'cloud-monthly2', title: 'Cloud', perks: [] },
          availablePlans: [], invoices: { results: [] }, accountReceivable: 0, accountPayable: 0,
          isStripeBilled: true, ...billing,
        },
      },
    },
  };
  const store = createStore((current: any = state, action: any) => action.type === 'set' ? action.state : current);
  act(() => {
    ReactDOM.render(
      <Provider store={store}>
        <MemoryRouter><BillingPage stripePromise={Promise.resolve(null)} /></MemoryRouter>
      </Provider>, container);
  });
  return { state, set: (next: any) => act(() => { store.dispatch({ type: 'set', state: next }); }) };
};
const sleep = () => act(async () => { await new Promise(resolve => setTimeout(resolve, 5)); });

beforeEach(() => {
  mockIsSelfHostLike.mockReturnValue(false);
  container = document.createElement('div');
  document.body.appendChild(container);
  dispatcher = {
    accountUpdateAdmin: jest.fn().mockRejectedValue({ status: 409 }),
    accountBillingAdmin: jest.fn().mockResolvedValue({}),
    accountBillingCheckoutSessionAdmin: jest.fn().mockResolvedValue({}),
    accountBillingPortalSessionAdmin: jest.fn().mockResolvedValue({}),
  };
  (ServerAdmin.get as jest.Mock).mockReturnValue({
    dispatchAdmin: () => Promise.resolve(dispatcher),
    isSuperAdminLoggedIn: () => false,
  });
});
afterEach(() => {
  act(() => { ReactDOM.unmountComponentAtNode(container); });
  container.remove();
});

test.each([Admin.SubscriptionStatus.Cancelled, Admin.SubscriptionStatus.Blocked])('%s Stripe customer can resubscribe', async status => {
  render(status, { payment: { brand: 'visa', last4: '4242', expiryMonth: 1, expiryYear: 2030 } });
  expect(button('Resume payments')).toBeUndefined();
  await click('Resubscribe');
  expect(dispatcher.accountBillingCheckoutSessionAdmin).toHaveBeenCalledWith({ planId: '' });
  expect(dispatcher.accountBillingPortalSessionAdmin).not.toHaveBeenCalled();
});

test('resubscribing with a remaining subscription opens the portal', async () => {
  dispatcher.accountBillingCheckoutSessionAdmin.mockRejectedValue({ status: 409 });
  render(Admin.SubscriptionStatus.Blocked);
  await click('Resubscribe');
  expect(dispatcher.accountBillingPortalSessionAdmin).toHaveBeenCalledTimes(1);
});

test.each(['sponsor-monthly', 'flat-yearly'])('resubscribing from %s without a fixed price opens the plan picker', async basePlanId => {
  render(Admin.SubscriptionStatus.Cancelled, { plan: { basePlanId, title: 'Custom', perks: [] } });
  expect(button('Submit plan')!.dataset.open).toBe('false');
  await click('Resubscribe');
  expect(button('Submit plan')!.dataset.open).toBe('true');
  expect(dispatcher.accountBillingCheckoutSessionAdmin).not.toHaveBeenCalled();
});

test('active customer is not offered to resubscribe', () => {
  render(Admin.SubscriptionStatus.Active);
  expect(button('Resubscribe')).toBeUndefined();
});

test('plan change that requires checkout continues there', async () => {
  render(Admin.SubscriptionStatus.Active);
  await click('Submit plan');
  expect(dispatcher.accountBillingCheckoutSessionAdmin).toHaveBeenCalledWith({ planId: 'cloud-monthly2' });
});

test('teammates can only be purchased with Stripe billing', () => {
  render(Admin.SubscriptionStatus.Active, { teammateMax: 1, isStripeBilled: false });
  expect(button('Add Teammate')).toBeUndefined();
  expect(button('Contact support to add teammates')).toBeDefined();
  // Moved to a lifetime plan, only the Stripe customer is left
  render(Admin.SubscriptionStatus.Active, { teammateMax: 1, plan: { basePlanId: 'lifetime2-lifetime', title: 'Lifetime', perks: [] } });
  expect(button('Add Teammate')).toBeUndefined();
  expect(button('Contact support to add teammates')).toBeDefined();
  render(Admin.SubscriptionStatus.Active, { teammateMax: 1 });
  expect(button('Add Teammate')).toBeDefined();
});

test('payment method added after the trial is only charged once the customer resumes', async () => {
  dispatcher.accountUpdateAdmin.mockResolvedValue({});
  render(Admin.SubscriptionStatus.NoPaymentMethod);
  expect(button('Resume payments')).toBeUndefined();
  render(Admin.SubscriptionStatus.NoPaymentMethod, { payment: { brand: 'visa', last4: '4242', expiryMonth: 1, expiryYear: 2030 } });
  await click('Resume payments');
  expect(dispatcher.accountUpdateAdmin).not.toHaveBeenCalled();
  await click('Resume subscription');
  expect(dispatcher.accountUpdateAdmin).toHaveBeenCalledWith({ accountUpdateAdmin: { resume: true } });
});

test.each([Admin.SubscriptionStatus.Cancelled, Admin.SubscriptionStatus.Blocked])('%s self-host can switch plan', status => {
  mockIsSelfHostLike.mockReturnValue(true);
  render(status, {
    isStripeBilled: false,
    plan: { basePlanId: 'selfhost-licensed', title: 'Licensed', perks: [] },
    availablePlans: [{ basePlanId: 'self-host', title: 'Open-source', perks: [] }],
  });
  expect(button('Switch plan')).toBeDefined();
});

test('current license can be checked again', async () => {
  mockIsSelfHostLike.mockReturnValue(true);
  dispatcher.accountUpdateAdmin.mockResolvedValue({});
  (ServerAdmin.get as jest.Mock).mockReturnValue({
    dispatchAdmin: () => Promise.resolve(dispatcher),
    isSuperAdminLoggedIn: () => true,
  });
  render(Admin.SubscriptionStatus.Blocked, { appliedLicenseKey: 'license' });
  await click('Change License');
  await click('Apply');
  expect(dispatcher.accountUpdateAdmin).toHaveBeenCalledWith({ accountUpdateAdmin: { applyLicenseKey: 'license' } });
});

test('balance is only overdue if there is a payment issue', () => {
  render(Admin.SubscriptionStatus.Active, { accountReceivable: 16 });
  expect(container.textContent).toContain('Due on next invoice:$16');
  expect(container.textContent).not.toContain('Overdue');
  render(Admin.SubscriptionStatus.ActivePaymentRetry, { accountReceivable: 16 });
  expect(container.textContent).toContain('Overdue:$16');
});

test.each([
  ['cloud-free', false, true],
  ['lifetime-lifetime', true, true],
  ['flat-yearly', false, true],
  ['flat-yearly', true, false],
  ['cloud-monthly2', true, false],
])('%s with Stripe customer %s is free: %s', (basePlanId, isStripeBilled, isFree) => {
  render(Admin.SubscriptionStatus.Active, { plan: { basePlanId, title: 'Plan', perks: [] }, isStripeBilled });
  expect(container.textContent!.includes('No payment required')).toBe(isFree);
  expect(container.textContent!.includes('Automatic renewal is active')).toBe(!isFree);
  expect(!button('Cancel payments')).toBe(isFree);
});

describe('billing cleared while the page is open', () => {
  test('is loaded again once', async () => {
    const { state, set } = render(Admin.SubscriptionStatus.NoPaymentMethod);
    set({ account: { ...state.account, billing: {} } });
    await sleep();
    expect(dispatcher.accountBillingAdmin).toHaveBeenCalledTimes(1);
  });
  test('is left to an update that already loads it', async () => {
    const { state, set } = render(Admin.SubscriptionStatus.Active);
    set({ account: { ...state.account, billing: {} } });
    set({ account: { ...state.account, billing: { status: Status.PENDING } } });
    await sleep();
    expect(dispatcher.accountBillingAdmin).not.toHaveBeenCalled();
  });
  test('is not loaded after signing out', async () => {
    const { set } = render(Admin.SubscriptionStatus.Active);
    set({ account: { account: {}, billing: {} } });
    await sleep();
    expect(dispatcher.accountBillingAdmin).not.toHaveBeenCalled();
  });
});

test('payment guide is completed once a payment method is on file', () => {
  (tourSetGuideState as jest.Mock).mockClear();
  render(Admin.SubscriptionStatus.ActiveTrial);
  expect(tourSetGuideState).not.toHaveBeenCalled();
  const { state, set } = render(Admin.SubscriptionStatus.ActiveTrial);
  const billing = { ...state.account.billing.billing, payment: { brand: 'visa', last4: '4242', expiryMonth: 1, expiryYear: 2030 } };
  set({ account: { ...state.account, billing: { status: Status.FULFILLED, billing } } });
  set({ account: { ...state.account, billing: { status: Status.FULFILLED, billing: { ...billing } } } });
  expect((tourSetGuideState as jest.Mock).mock.calls.map(([guideId]) => guideId)).toEqual(['add-payment']);
});
