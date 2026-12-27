// SPDX-FileCopyrightText: 2019-2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
import * as assert from 'assert';
import { createRobotsCheck } from './robots';

async function main() {
  let now = 0;
  let lookups: string[] = [];
  let fail = false;
  const check = createRobotsCheck(async hostname => {
    lookups.push(hostname);
    if (fail) throw new Error('unavailable');
    return hostname !== 'hidden.example.com';
  }, () => now);

  assert.deepStrictEqual(await Promise.all([check('a.example.com', 'c'), check('a.example.com', 'c')]), ['allow', 'allow']);
  assert.strictEqual(await check('a.example.com', 'c'), 'allow');
  assert.strictEqual(await check('hidden.example.com', 'c'), 'deny');
  assert.strictEqual(await check('hidden.example.com', 'c'), 'deny');
  assert.deepStrictEqual(lookups, ['a.example.com', 'hidden.example.com']);
  now += 60 * 1000;
  await check('a.example.com', 'c');
  assert.strictEqual(lookups.length, 3);
  console.log('  PASS  robots result is cached per host');

  assert.strictEqual(await check('a'.repeat(254), 'c'), 'deny');
  assert.strictEqual(lookups.length, 3);
  console.log('  PASS  robots does not look up a host name that is too long');

  fail = true;
  const log = console.log;
  console.log = () => { };
  assert.strictEqual(await check('down.example.com', 'c'), 'allow');
  console.log = log;
  fail = false;
  await check('down.example.com', 'c');
  assert.strictEqual(lookups.length, 5);
  console.log('  PASS  robots failure is not cached');

  lookups = [];
  for (let i = 0; i < 200; i++) await check(`${i}.example.com`, 'scanner');
  assert.strictEqual(lookups.length, 120);
  assert.strictEqual(await check('new.example.com', 'scanner'), 'limited');
  assert.strictEqual(await check('0.example.com', 'scanner'), 'allow');
  assert.strictEqual(await check('new.example.com', 'other'), 'allow');
  for (let i = 0; i < 200; i++) assert.strictEqual(await check(`u${i}.example.com`), 'allow');
  now += 60 * 1000;
  assert.strictEqual(await check('later.example.com', 'scanner'), 'allow');
  console.log('  PASS  robots lookups are limited per client');

  lookups = [];
  for (let i = 0; i <= 10000; i++) await check(`many${i}.example.com`);
  await check('many0.example.com');
  assert.strictEqual(lookups.length, 10002);
  await check('many10000.example.com');
  assert.strictEqual(lookups.length, 10002);
  console.log('  PASS  robots cache is bounded');
}

main().catch(err => {
  console.error(err);
  process.exit(1);
});
