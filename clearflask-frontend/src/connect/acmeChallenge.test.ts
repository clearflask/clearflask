/**
 * @jest-environment node
 */
// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import acmeChallenge from './acmeChallenge';

const mockGet = jest.fn();
jest.mock('./serverConnect', () => ({
  __esModule: true,
  default: { get: () => ({ dispatch: () => ({ certChallengeHttpGetConnect: mockGet }) }) },
}));

beforeEach(() => {
  mockGet.mockReset();
  jest.spyOn(console, 'log').mockImplementation(() => { });
});

const request = async (key: string) => {
  const res: any = { status: jest.fn(() => res), send: jest.fn(() => res) };
  await acmeChallenge({ params: { key } } as any, res);
  expect(res.send).toHaveBeenCalledTimes(1);
  return [res.status.mock.calls[0][0], res.send.mock.calls[0][0]];
};
const token = 'evaGxfADs6pSRb2LAv9IZf17Dt3juxGJ-PCt92wr-oA';

test('known token is answered', async () => {
  mockGet.mockResolvedValue({ result: 'answer' });
  expect(await request(token)).toEqual([200, 'answer']);
});

test.each([[404, 404], [400, 500], [500, 500], [undefined, 500]])('backend failure %s is answered with %s', async (status, expected) => {
  mockGet.mockRejectedValue({ status });
  expect((await request(token))[0]).toBe(expected);
});

test.each(['a'.repeat(9000), 'a'.repeat(201), 'a b', 'a/b', '\u00e9'])('anything other than a token is not looked up', async key => {
  expect((await request(key))[0]).toBe(404);
  expect(mockGet).not.toHaveBeenCalled();
});
