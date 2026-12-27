// SPDX-FileCopyrightText: 2019-2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
import * as assert from 'assert';
import { getBanClient, isBanned, isHostNotFound, isProbePath, isStrikeable, normalizeIp, recordHostNotFound, recordStrike } from './banlist';

// Tests share module state via the Maps inside banlist.ts. Each test below
// uses a distinct subnet so it can't be polluted by a previous test.

let failures = 0;
function run(name: string, fn: () => void) {
  try {
    fn();
    console.log(`  PASS  ${name}`);
  } catch (e) {
    failures++;
    console.error(`  FAIL  ${name}`);
    console.error(e);
  }
}

run('normalizeIp strips ::ffff: prefix', () => {
  assert.strictEqual(normalizeIp('::ffff:1.2.3.4'), '1.2.3.4');
  assert.strictEqual(normalizeIp('1.2.3.4'), '1.2.3.4');
  assert.strictEqual(normalizeIp('2001:db8::1'), '2001:db8::1');
  assert.strictEqual(normalizeIp(undefined), undefined);
});

run('isBanned is false for unseen IP', () => {
  assert.strictEqual(isBanned('10.10.0.1'), false);
});

run('19 strikes (one below threshold) do not ban', () => {
  for (let i = 0; i < 19; i++) recordStrike('10.10.1.1', `t${i}/`);
  assert.strictEqual(isBanned('10.10.1.1'), false);
});

run('20th strike triggers ban', () => {
  for (let i = 0; i < 20; i++) recordStrike('10.10.2.1', `t${i}/`);
  assert.strictEqual(isBanned('10.10.2.1'), true);
});

run('/24 grouping: 20 strikes spread across subnet still bans', () => {
  for (let i = 1; i <= 20; i++) recordStrike(`10.10.3.${i}`, `t${i}/`);
  // any IP in the /24 should now be banned
  assert.strictEqual(isBanned('10.10.3.1'), true);
  assert.strictEqual(isBanned('10.10.3.42'), true);
  assert.strictEqual(isBanned('10.10.3.255'), true);
});

run('/24 grouping: adjacent subnet is not banned', () => {
  for (let i = 0; i < 20; i++) recordStrike('10.10.4.1', `t${i}/`);
  assert.strictEqual(isBanned('10.10.4.1'), true);
  assert.strictEqual(isBanned('10.10.5.1'), false);
});

run('IPv4-mapped IPv6 (::ffff:) is grouped by /24 once normalized', () => {
  for (let i = 1; i <= 20; i++) recordStrike(normalizeIp(`::ffff:10.10.6.${i}`)!, `t${i}/`);
  assert.strictEqual(isBanned('10.10.6.99'), true);
});

run('IPv6 /64 grouping: strikes spread across /64 still ban', () => {
  for (let i = 1; i <= 20; i++) recordStrike(`2001:db8:0:1::${i.toString(16)}`, `t${i}/`);
  assert.strictEqual(isBanned('2001:db8:0:1::1'), true);
  assert.strictEqual(isBanned('2001:db8:0:1::ffff'), true);
  assert.strictEqual(isBanned('2001:db8:0:1:abcd:ef01:2345:6789'), true);
});

run('IPv6 /64 grouping: adjacent /64 is not banned', () => {
  for (let i = 0; i < 20; i++) recordStrike('2001:db8:0:2::1', `t${i}/`);
  assert.strictEqual(isBanned('2001:db8:0:2::1'), true);
  assert.strictEqual(isBanned('2001:db8:0:3::1'), false);
});

run('IPv6 /64 normalization: equivalent forms hit the same bucket', () => {
  // 2001:0db8:0000:0004::1 and 2001:db8:0:4::1 are the same /64 prefix.
  for (let i = 0; i < 19; i++) recordStrike('2001:0db8:0000:0004::1', `t${i}/`);
  recordStrike('2001:db8:0:4::abcd', 't19/');
  assert.strictEqual(isBanned('2001:db8:0:4::1'), true);
});

run('IPv6 /64: full 8-hextet form (no ::) is bucketed', () => {
  for (let i = 0; i < 20; i++) {
    recordStrike(`2001:0db8:0000:0005:0000:0000:0000:000${i.toString(16)}`, `t${i}/`);
  }
  assert.strictEqual(isBanned('2001:db8:0:5::1'), true);
});

run('IPv6 /64: zone id is stripped before bucketing', () => {
  for (let i = 0; i < 19; i++) recordStrike('fe80::1%eth0', `t${i}/`);
  recordStrike('fe80::abcd%eth1', 't19/');
  // both share fe80:0:0:0::/64 — different zone ids must not split the bucket
  assert.strictEqual(isBanned('fe80::beef'), true);
});

run('IPv6 /64: malformed input falls back to per-key (no ban leakage)', () => {
  // Unparseable inputs use the raw string as the key — they shouldn't accidentally
  // collide with valid IPv6 buckets, and they shouldn't crash.
  for (let i = 0; i < 19; i++) recordStrike(':::garbage', `t${i}/`);
  assert.strictEqual(isBanned(':::garbage'), false); // 19 strikes, no ban yet
  assert.strictEqual(isBanned('2001:db8:0:6::1'), false); // unrelated /64 unaffected
});

run('IPv6 /64: too few segments without :: returns to per-key fallback', () => {
  for (let i = 0; i < 20; i++) recordStrike('2001:db8:bad', `t${i}/`); // only 3 segments, no ::
  // Treated as opaque key, so this exact string is now banned…
  assert.strictEqual(isBanned('2001:db8:bad'), true);
  // …but it doesn't leak into the real 2001:db8:0:0::/64 bucket.
  assert.strictEqual(isBanned('2001:db8::1'), false);
});

run('unique targets: refreshing the same dead link 100 times is one strike, no ban', () => {
  for (let i = 0; i < 100; i++) recordStrike('10.10.7.1', 'dead.example.com/');
  assert.strictEqual(isBanned('10.10.7.1'), false);
});

run('unique targets: repeats do not count but new targets still accumulate to a ban', () => {
  for (let i = 0; i < 50; i++) recordStrike('10.10.8.1', 'same.example.com/');
  assert.strictEqual(isBanned('10.10.8.1'), false);
  for (let i = 0; i < 19; i++) recordStrike('10.10.8.1', `scan${i}.example.com/`);
  assert.strictEqual(isBanned('10.10.8.1'), true);
});

run('behind a proxy: a banned client does not lock out other clients of the same proxy', () => {
  for (let i = 0; i < 20; i++) recordStrike('10.10.20.1', `t${i}/`, '203.0.113.5');
  assert.strictEqual(isBanned('10.10.20.1', '203.0.113.5'), true);
  assert.strictEqual(isBanned('10.10.20.1', '203.0.113.99'), true); // same /24
  assert.strictEqual(isBanned('10.10.20.1', '198.51.100.7'), false);
  assert.strictEqual(isBanned('10.10.20.1'), false);
});

run('direct connections ignore the forwarded address', () => {
  assert.deepStrictEqual(getBanClient('::ffff:203.0.113.5', '1.2.3.4'), { ip: '203.0.113.5' });
  assert.deepStrictEqual(getBanClient('203.0.113.5', '1.2.3.4', '1'), { ip: '203.0.113.5' });
  assert.deepStrictEqual(getBanClient('203.0.113.5', undefined, ''), { ip: '203.0.113.5' });
  assert.deepStrictEqual(getBanClient('2001:db8::1', '1.2.3.4'), { ip: '2001:db8::1' });
  assert.strictEqual(getBanClient(undefined, '1.2.3.4'), undefined);
});

run('proxied connections use the forwarded address, or nothing if there is none', () => {
  for (const proxy of ['10.0.0.2', '172.17.0.1', '192.168.1.1', '127.0.0.1', '::1', 'fd00::2']) {
    assert.deepStrictEqual(getBanClient(proxy, '1.2.3.4'), { ip: proxy, forwardedFor: '1.2.3.4' });
    assert.strictEqual(getBanClient(proxy, undefined), undefined);
  }
  assert.deepStrictEqual(getBanClient('203.0.113.5', '1.2.3.4', '2'), { ip: '203.0.113.5', forwardedFor: '1.2.3.4' });
  assert.deepStrictEqual(getBanClient('172.32.0.1', '1.2.3.4'), { ip: '172.32.0.1' });
});

run('a made up forwarded address cannot ban the real client at that address', () => {
  for (let i = 0; i < 20; i++) recordStrike('10.10.21.1', `t${i}/`, '10.10.22.1');
  assert.strictEqual(isBanned('10.10.21.1', '10.10.22.1'), true);
  assert.strictEqual(isBanned('10.10.22.1'), false);
});

run('strikes: direct visits and clients without fetch metadata count', () => {
  assert.strictEqual(isStrikeable({ accept: 'text/html' }), true);
  assert.strictEqual(isStrikeable({ accept: 'text/html,*/*', 'sec-fetch-dest': 'document', 'sec-fetch-site': 'none' }), true);
  assert.strictEqual(isStrikeable({ accept: 'text/html', 'sec-fetch-dest': 'document', 'sec-fetch-site': 'none', 'sec-fetch-user': '?1' }), true);
});

run('strikes: pages loaded by another site do not count', () => {
  assert.strictEqual(isStrikeable({ accept: 'image/png' }), false);
  assert.strictEqual(isStrikeable({}), false);
  assert.strictEqual(isStrikeable({ accept: 'text/html', 'sec-fetch-dest': 'iframe', 'sec-fetch-site': 'cross-site' }), false);
  assert.strictEqual(isStrikeable({ accept: 'text/html', 'sec-fetch-dest': 'iframe', 'sec-fetch-site': 'same-origin' }), false);
  assert.strictEqual(isStrikeable({ accept: 'text/html', 'sec-fetch-dest': 'document', 'sec-fetch-site': 'cross-site' }), false);
  // Another customer's portal is same-site, not same-origin
  assert.strictEqual(isStrikeable({ accept: 'text/html', 'sec-fetch-dest': 'document', 'sec-fetch-site': 'same-site' }), false);
  // A portal's own scripts can navigate its visitors
  assert.strictEqual(isStrikeable({ accept: 'text/html', 'sec-fetch-dest': 'document', 'sec-fetch-site': 'same-origin' }), false);
});

run('made up forwarded addresses do not grow memory without bound or stop bans', () => {
  for (let i = 0; i < 12000; i++) recordStrike('10.10.23.1', 't/', `fake-${i}`);
  for (let i = 0; i < 20; i++) recordStrike('10.10.24.1', `t${i}/`);
  assert.strictEqual(isBanned('10.10.24.1'), true);
});

run('host-not-found cache: unseen host is not cached', () => {
  assert.strictEqual(isHostNotFound('fresh.example.com'), false);
});

run('host-not-found cache: recorded host is cached', () => {
  recordHostNotFound('mx1.example.com');
  assert.strictEqual(isHostNotFound('mx1.example.com'), true);
  assert.strictEqual(isHostNotFound('other.example.com'), false);
});

run('host-not-found cache: entry expires after TTL', () => {
  const now = Date.now();
  recordHostNotFound('ttl.example.com', now);
  assert.strictEqual(isHostNotFound('ttl.example.com', now + 4 * 60 * 1000), true);
  assert.strictEqual(isHostNotFound('ttl.example.com', now + 6 * 60 * 1000), false);
  // Expired entry is evicted, not resurrected
  assert.strictEqual(isHostNotFound('ttl.example.com', now + 4 * 60 * 1000), false);
});

run('host-not-found cache: full of live entries stops growing but keeps existing', () => {
  const now = Date.now();
  for (let i = 0; i < 5000; i++) recordHostNotFound(`bulk${i}.example.com`, now);
  recordHostNotFound('overflow.example.com', now);
  assert.strictEqual(isHostNotFound('overflow.example.com', now), false);
  assert.strictEqual(isHostNotFound('bulk0.example.com', now), true);
  // Existing key can still refresh its TTL at capacity
  recordHostNotFound('bulk0.example.com', now + 1000);
  assert.strictEqual(isHostNotFound('bulk0.example.com', now + 5 * 60 * 1000 + 500), true);
});

run('probe paths: exploit scanner targets are recognized', () => {
  [
    '/.env', '/.env.local', '/www/.env', '/.git/config', '/.aws/credentials',
    '/wp-config.php', '/wp-config.php.bak', '/xmlrpc.php', '/index.php/x',
    '/wp-json/gravitysmtp/v1/tests/mock-data', '/wp-content/plugins/x', '/WP-ADMIN/',
    '/%c0%ae/WEB-INF/web.xml', '/theme/META-INF/x', '/cgi-bin/test',
    '/agc/vicidial_mysqli_errors.txt.bak', '/anchor/errors.log', '/backup.sql', '/config.yml',
  ].forEach(path => assert.strictEqual(isProbePath(path), true, path));
});

run('probe paths: real ClearFlask routes are not probes', () => {
  [
    '/', '/feedback', '/roadmap', '/post/macos-app-support-9yg', '/embed/post/x-y-z',
    '/user/abc123', '/account', '/dashboard/settings/project/onboarding', '/e/abc',
    '/product/integrations', '/sso', '/oauth', '/static/js/main.1a2b3c.js', '/manifest.json',
    '/sw.js', '/favicon.ico', '/robots.txt', '/.well-known/acme-challenge/abc',
    '/wp', '/wp-is-not-a-dir-here', '/environment', '/changelog',
  ].forEach(path => assert.strictEqual(isProbePath(path), false, path));
});

if (failures > 0) {
  console.error(`\n${failures} test(s) failed`);
  process.exit(1);
} else {
  console.log('\nAll banlist tests passed');
}
