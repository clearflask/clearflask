/**
 * @jest-environment node
 */
// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import tls from 'tls';
import sniCallback from './sniCallback';

const mockGet = jest.fn();
jest.mock('./serverConnect', () => ({
  __esModule: true,
  default: { get: () => ({ dispatch: () => ({ certGetOrCreateConnect: mockGet }) }) },
}));

const response = (altnames: string[] = []) => ({
  keypair: { privateKeyPem: 'not a key' },
  cert: { cert: 'not a cert', chain: 'not a chain', altnames, expiresAt: Date.now() + 1000000 },
});

// Cache entries hold timers that would keep the test process running
beforeAll(() => {
  (jest as any).useFakeTimers('modern');
});

afterAll(() => {
  jest.useRealTimers();
});

beforeEach(() => {
  mockGet.mockReset();
  jest.restoreAllMocks();
  jest.spyOn(console, 'log').mockImplementation(() => { });
  jest.spyOn(console, 'error').mockImplementation(() => { });
});

const handshake = async (servername: string) => {
  const callback = jest.fn();
  await sniCallback(servername, callback);
  expect(callback).toHaveBeenCalledTimes(1);
  return callback.mock.calls[0];
};

test('unusable certificate refuses the handshake and is requested again after a minute only', async () => {
  mockGet.mockResolvedValue(response());
  for (let i = 0; i < 2; i++) {
    const [err, context] = await handshake('unusable.customer.org');
    expect(err).toBeInstanceOf(Error);
    expect(context).toBeNull();
  }
  expect(mockGet).toHaveBeenCalledTimes(1);
  jest.advanceTimersByTime(60 * 1000);
  await handshake('unusable.customer.org');
  expect(mockGet).toHaveBeenCalledTimes(2);
});

test.each([404, 503, 500])('backend failure %s refuses the handshake and is not requested again', async status => {
  mockGet.mockRejectedValue({ status });
  for (let i = 0; i < 2; i++) {
    expect((await handshake(`failed-${status}.customer.org`))[0]).toBeInstanceOf(Error);
  }
  expect(mockGet).toHaveBeenCalledTimes(1);
});

test('usable certificate is served to every name it covers', async () => {
  const context: any = {};
  jest.spyOn(tls, 'createSecureContext').mockReturnValue(context);
  mockGet.mockResolvedValue(response(['*.wild.org']));
  for (const servername of ['foo.wild.org', 'Foo.wild.org.', 'bar.wild.org']) {
    const [err, served] = await handshake(servername);
    expect(err).toBeNull();
    expect(served).toBe(context);
  }
  expect(mockGet).toHaveBeenCalledTimes(1);
});
