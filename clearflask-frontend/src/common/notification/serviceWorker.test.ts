// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
import fs from 'fs';
import path from 'path';

const loadServiceWorker = () => {
  const listeners: { [type: string]: (event: any) => void } = {};
  const clients = {
    matchAll: jest.fn().mockResolvedValue([]),
    openWindow: jest.fn().mockResolvedValue(undefined),
  };
  const self = {
    addEventListener: (type: string, listener: (event: any) => void) => { listeners[type] = listener; },
    registration: { showNotification: jest.fn().mockResolvedValue(undefined) },
  };
  // eslint-disable-next-line no-new-func
  new Function('self', 'clients', fs.readFileSync(path.join(__dirname, '../../../public/sw.js'), 'utf8'))(self, clients);
  return { listeners, clients, self };
};

const click = (listener: (event: any) => void, data: any) => {
  const event = { action: '', notification: { data, close: jest.fn() }, waitUntil: jest.fn() };
  listener(event);
  expect(event.notification.close).toHaveBeenCalled();
  expect(event.waitUntil).toHaveBeenCalledTimes(1);
};

test('clicking a notification opens its link', async () => {
  const { listeners, clients, self } = loadServiceWorker();
  const url = 'https://portal.example/post/abc?authToken=token';
  const payload = { notificationTitle: 'title', notificationOptions: { body: 'body', data: { url } } };
  let shown;
  listeners['push']({ data: { json: () => payload }, waitUntil: promise => { shown = promise; } });
  await shown;
  expect(self.registration.showNotification).toHaveBeenCalledWith('title', payload.notificationOptions);

  click(listeners['notificationclick'], payload.notificationOptions.data);
  expect(clients.openWindow).toHaveBeenLastCalledWith(url);
});

test('clicking a notification without a link opens the portal', () => {
  const { listeners, clients } = loadServiceWorker();
  click(listeners['notificationclick'], null);
  expect(clients.openWindow).toHaveBeenLastCalledWith('/');
});
