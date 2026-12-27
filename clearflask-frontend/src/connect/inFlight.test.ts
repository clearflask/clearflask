// SPDX-FileCopyrightText: 2019-2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
import * as assert from 'assert';
import { shareInFlight } from './inFlight';

async function main() {
  const calls: string[] = [];
  let settle: Array<{ resolve: (value: string) => void, reject: (error: Error) => void }> = [];
  const load = shareInFlight<string>(key => {
    calls.push(key);
    return new Promise((resolve, reject) => settle.push({ resolve, reject }));
  });

  const first = load('a');
  const second = load('a');
  const other = load('b');
  assert.deepStrictEqual(calls, ['a', 'b']);
  settle[0].resolve('A');
  settle[1].resolve('B');
  assert.deepStrictEqual(await Promise.all([first, second, other]), ['A', 'A', 'B']);

  settle = [];
  const failing = [load('a'), load('a')];
  assert.deepStrictEqual(calls, ['a', 'b', 'a']);
  settle[0].reject(new Error('failed'));
  await Promise.all(failing.map(promise => assert.rejects(promise, /failed/)));

  load('a');
  assert.strictEqual(calls.length, 4);
  console.log('  PASS  shareInFlight');
}

main().catch(err => {
  console.error(err);
  process.exit(1);
});
