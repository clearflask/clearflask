// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import { getPostStatusIframeSrc } from '../../app/PostStatusIframe';
import { getMinutesToUtc } from '../../common/util/dateUtil';
import { toDomain, toDomains, websiteEmailDomain } from '../../common/util/safeUrl';
import { isFreePlan } from '../../common/util/stripePlanIds';
import { inviteModerators } from './inviteModerators';
import { refreshJiraStatusSync, suggestJiraStatusMap } from './jiraStatusMap';

test('domain is taken out of what is commonly entered', () => {
  expect(websiteEmailDomain('https://www.Example.com/about?a=b')).toBe('example.com');
  expect(websiteEmailDomain('www.example.com:8080')).toBe('example.com');
  expect(websiteEmailDomain('https://example.com/@me')).toBe('example.com');
  expect(websiteEmailDomain(undefined)).toBe('');
  expect(toDomain(' @Example.com ')).toBe('example.com');
  expect(toDomain('joe@example.com')).toBe('example.com');
  expect(toDomains(['company.com/en', '', 'Company.com', 'other.com'])).toEqual(['company.com', 'other.com']);
});

test('failed invites are kept and do not stop the others', async () => {
  const userCreateAdmin = jest.fn().mockImplementation(async ({ userCreateAdmin: { email } }) => {
    if (email === 'taken@example.com') throw new Error('expected');
  });
  const server = { getProjectId: () => 'project', dispatchAdmin: async () => ({ userCreateAdmin }) as any };
  await expect(inviteModerators(server, ['taken@example.com', 'new@example.com'])).resolves.toEqual(['taken@example.com']);
  expect(userCreateAdmin).toHaveBeenLastCalledWith({ projectId: 'project', userCreateAdmin: { email: 'new@example.com', isMod: true } });
});

test('statuses are matched by name', () => {
  expect(suggestJiraStatusMap(
    [{ statusId: 'a', name: 'Progress' }, { statusId: 'b', name: 'Planned' }],
    [{ name: 'In progress' }, { name: 'Done' }])).toEqual({ a: 'In progress' });
});

test('mappings of a previous category are replaced', () => {
  const cfStatuses = [{ statusId: 'b1', name: 'Planned' }, { statusId: 'b2', name: 'Done' }];
  const stale = { statusMap: { a1: 'To do' }, defaultCfStatusId: 'a1', defaultJiraStatusName: 'To do' };
  expect(refreshJiraStatusSync(stale, cfStatuses)).toEqual({ statusMap: {}, defaultCfStatusId: undefined, defaultJiraStatusName: 'To do' });
  expect(refreshJiraStatusSync(stale, cfStatuses, [{ name: 'Done' }])).toEqual({ statusMap: { b2: 'Done' }, defaultCfStatusId: undefined, defaultJiraStatusName: 'To do' });

  const current = { statusMap: { b1: 'To do' }, defaultCfStatusId: 'b2' };
  expect(refreshJiraStatusSync(current, cfStatuses, [{ name: 'Done' }])).toBe(current);
  // Category was deleted
  expect(refreshJiraStatusSync(stale, [], [{ name: 'Done' }])).toBe(stale);
});

test('status is embedded from the address of the project', () => {
  const config = { fontSize: '14px' } as any;
  expect(getPostStatusIframeSrc('post', { slug: 'renamed' }, config)).toBe('http://renamed.localhost/embed-status/post/post?fontSize=14px');
  expect(getPostStatusIframeSrc('post', { slug: 'renamed', domain: 'feedback.example.com' })).toBe('http://feedback.example.com/embed-status/post/post');
  expect(getPostStatusIframeSrc('post')).toBe('http://product.localhost/embed-status/post/post');
});

test('time zones ahead of UTC are subtracted', () => {
  expect(getMinutesToUtc('120')).toBe(-120);
  expect(getMinutesToUtc('-300')).toBe(300);
  expect(getMinutesToUtc('-')).toBe(0);
  expect(getMinutesToUtc()).toBe(new Date().getTimezoneOffset());
});

test('flat plan is only free without a Stripe customer', () => {
  expect(isFreePlan('lifetime-lifetime', true)).toBe(true);
  expect(isFreePlan('flat-yearly', false)).toBe(true);
  expect(isFreePlan('flat-yearly', true)).toBe(false);
  expect(isFreePlan('cloud-yearly', false)).toBe(false);
});
