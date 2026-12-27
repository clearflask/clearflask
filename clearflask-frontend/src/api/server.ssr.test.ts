/**
 * @jest-environment node
 */
// SPDX-FileCopyrightText: 2019-2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
import Cache from '../common/util/cache';
import windowIso, { getSsrRequestContext, SsrRequestContext } from '../common/windowIso';
import { DispatchProps, Server } from './server';

const win = windowIso as any;

function startRender(): SsrRequestContext {
  win.awaitPromises = [];
  win.staticRouterContext = {};
  return getSsrRequestContext()!;
}

function deferredDispatcher() {
  let reject!: (err: any) => void;
  const pending = new Promise((_, rej) => { reject = rej; });
  return {
    reject,
    dispatcher: {
      configBindSlug: function configBindSlug(_req: any) { return pending; },
      ideaGet: function ideaGet(_req: any) { return pending; },
    },
  };
}

const dispatch = (dispatcher: any, props: DispatchProps = {}) => Server.__dispatch<any>(
  { ssr: true, ssrStatusPassthrough: true, ...props }, dispatcher, new Cache(1000));
const flush = () => new Promise(resolve => setImmediate(resolve));

test('a failed call only affects the request that made it', async () => {
  const { dispatcher, reject } = deferredDispatcher();
  const failing = startRender();
  const call = dispatch(dispatcher).then(d => d.configBindSlug({ slug: 'missing' }));

  const other = startRender();
  await flush();
  reject({ status: 404 });
  await call;

  expect(failing.staticRouterContext).toEqual({ statusCode: 404, projectNotFound: true });
  expect(failing.awaitPromises.length).toBeGreaterThan(0);
  expect(other.staticRouterContext).toEqual({});
  expect(other.awaitPromises).toEqual([]);
});

test('a context captured earlier is used when dispatching after an await', async () => {
  const { dispatcher, reject } = deferredDispatcher();
  const failing = startRender();
  const other = startRender();
  const call = dispatch(dispatcher, { ssrRequestContext: failing }).then(d => d.configBindSlug({ slug: 'missing' }));
  await flush();
  reject({ status: 500 });
  await call;

  expect(failing.staticRouterContext).toEqual({ statusCode: 500 });
  expect(other.staticRouterContext).toEqual({});
  expect(other.awaitPromises).toEqual([]);
});

test('a missing post does not mean the project is missing', async () => {
  const { dispatcher, reject } = deferredDispatcher();
  const request = startRender();
  const call = dispatch(dispatcher).then(d => d.ideaGet({ ideaId: 'missing' }));
  await flush();
  reject({ status: 404 });
  await call;

  expect(request.staticRouterContext).toEqual({ statusCode: 404 });
});
