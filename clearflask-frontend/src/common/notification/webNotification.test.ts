// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import WebNotification, { Status } from './webNotification';

test('unsubscribes the browser subscription made in an earlier visit', async () => {
  let subscribed = true;
  const subscription = {
    unsubscribe() {
      // Browsers refuse to call it detached from the subscription
      if (this !== subscription) throw new TypeError('Illegal invocation');
      subscribed = false;
      return Promise.resolve(true);
    },
  };
  Object.defineProperty(window.navigator, 'serviceWorker', {
    configurable: true,
    value: { getRegistration: async () => ({ pushManager: { getSubscription: async () => subscribed ? subscription : null } }) },
  });

  const webNotification = new WebNotification();
  expect(await webNotification.isSubscribed()).toBe(true);
  await webNotification.unsubscribe();
  expect(await webNotification.isSubscribed()).toBe(false);
  await webNotification.unsubscribe();
});

test('does nothing in browsers without service workers', async () => {
  Object.defineProperty(window.navigator, 'serviceWorker', { configurable: true, value: undefined });
  const webNotification = new WebNotification();
  expect(await webNotification.isSubscribed()).toBe(false);
  await webNotification.unsubscribe();
});

describe('key of the server', () => {
  const KEY = 'BP9VGiKBRz1O5xzZDh_QBS8t9HJHITCmh4qr4M07gSiA03IFoFiusd4DMmILjWoUOwEnlStidlofxldYb1-qLJ0';
  const OTHER_KEY = 'BP7Bm7jiQKOFKJTO2LEDVidsA_OtlHfsIeFZLZjc015R8iARXNX5QL5yWd3XGxmRkhII5kQrv97IjMQHpVJDO2U=';
  let subscription: any;
  const calls: string[] = [];
  const setup = (existingKey?: string) => {
    calls.length = 0;
    const createSubscription = (id: string, applicationServerKey: Uint8Array) => ({
      options: { applicationServerKey: applicationServerKey.buffer },
      unsubscribe: async () => { calls.push('unsubscribe'); subscription = null; return true; },
      toJSON: () => id,
    });
    const webNotification = new WebNotification();
    subscription = existingKey ? createSubscription('old', webNotification._urlB64ToUint8Array(existingKey)) : null;
    const registration = {
      pushManager: {
        getSubscription: async () => subscription,
        subscribe: async ({ applicationServerKey }) => {
          calls.push('subscribe');
          return subscription = createSubscription('new', applicationServerKey);
        },
      },
    };
    Object.defineProperty(window.navigator, 'serviceWorker', {
      configurable: true, value: { getRegistration: async () => registration, register: async () => registration, ready: Promise.resolve() },
    });
    webNotification.mockSetStatus(Status.Granted);
    webNotification.setServerPublicKey(KEY);
    return webNotification;
  };

  test('is used to subscribe', async () => {
    const webNotification = setup();
    expect(await webNotification.askPermission()).toEqual({ type: 'success', token: '"new"' });
    expect(Array.from(new Uint8Array(subscription.options.applicationServerKey))).toEqual(Array.from(webNotification._urlB64ToUint8Array(KEY)));
  });
  test('replaces a subscription made with another key', async () => {
    expect(await setup(OTHER_KEY).renewIfKeyChanged()).toBe('"new"');
    expect(calls).toEqual(['unsubscribe', 'subscribe']);
  });
  test('is not forgotten if a response does not carry it', async () => {
    const webNotification = setup(KEY);
    webNotification.setServerPublicKey(undefined);
    expect(await webNotification.renewIfKeyChanged()).toBeUndefined();
    expect(calls).toEqual([]);
  });
  test('leaves a working or missing subscription alone', async () => {
    expect(await setup(KEY).renewIfKeyChanged()).toBeUndefined();
    expect(await setup().renewIfKeyChanged()).toBeUndefined();
    expect(calls).toEqual([]);
  });
});
