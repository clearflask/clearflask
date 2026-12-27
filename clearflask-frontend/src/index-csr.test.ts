// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
const load = (env: string) => {
  const init = jest.fn();
  (window as any).ENV = env;
  jest.isolateModules(() => {
    jest.doMock('@sentry/react', () => ({ init }));
    jest.doMock('@loadable/component', () => ({ loadableReady: jest.fn() }));
    jest.doMock('./i18n-csr', () => ({ getI18n: jest.fn(), applyUserSelection: jest.fn() }));
    jest.doMock('./Main', () => () => null);
    require('./index-csr');
  });
  return init;
};

test.each(['selfhost', 'platform'])('%s does not report errors to ClearFlask', env => {
  expect(load(env)).not.toHaveBeenCalled();
});
test('error reporting starts only after tokens left the URL', () => {
  window.history.replaceState(null, '', '/post/x?authToken=secret');
  expect(load('local')).toHaveBeenCalledTimes(1);
  expect(window.location.search).toBe('');
});

export {};
