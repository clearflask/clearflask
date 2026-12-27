// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import WebNotification from './webNotification';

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
