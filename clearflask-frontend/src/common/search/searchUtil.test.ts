// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import { applyPostLabels, groupLabels, postSearchToLabels, PostFilterType } from './searchUtil';

const category = (id: string, tagGroupName: string) => ({
  categoryId: id,
  name: id,
  workflow: { statuses: [{ statusId: `${id}-status`, name: 'new' }, { statusId: `${id}-status2`, name: 'done' }] },
  tagging: {
    tags: [{ tagId: `${id}-tag`, name: 'tag' }, { tagId: `${id}-tag2`, name: 'tag2' }],
    tagGroups: [{ tagGroupId: 'g', name: tagGroupName, tagIds: [`${id}-tag`, `${id}-tag2`] }],
  },
});
const config = (tagGroupName = 'Group') => ({ content: { categories: [category('a', tagGroupName), category('b', tagGroupName)] } }) as any;
const explorer = { allowSearch: { enableSort: true, enableSearchText: true, enableSearchByCategory: true, enableSearchByStatus: true, enableSearchByTag: true }, search: {}, display: {} } as any;

test('applying a filter keeps the search text and dates', () => {
  const filterCreatedStart = new Date(0);
  expect(applyPostLabels(config(), explorer, { searchText: 'text', filterCreatedStart, filterStatusIds: ['a-status'] } as any, ['Category:a', 'Sort:New']))
    .toEqual({ searchText: 'text', filterCreatedStart, filterCategoryIds: ['a'], sortBy: 'New' });
});

test('changing category drops the filters of the previous one', () => {
  expect(applyPostLabels(config(), explorer, {}, ['Category:a', 'Status:a-status', 'Tag:a-tag', 'Category:b'], true))
    .toEqual({ filterCategoryIds: ['b'] });
  expect(applyPostLabels(config(), explorer, {}, ['Category:a', 'Category:b', 'Status:a-status', 'Tag:b-tag']))
    .toEqual({ filterCategoryIds: ['a', 'b'], filterStatusIds: ['a-status'], filterTagIds: ['b-tag'] });
  expect(applyPostLabels(config(), explorer, {}, ['Status:a-status']))
    .toEqual({ filterStatusIds: ['a-status'] });
});

test.each(['Category', 'Status', 'Sort', 'Search', 'Area: UI'])('tags of a group named %s are applied as tags', name => {
  const labels = postSearchToLabels(config(name), explorer, { filterCategoryIds: ['a'] }, true);
  const tag = labels.options.find(label => label.label === 'tag')!;
  expect(tag.groupBy).toBe(name);
  expect(applyPostLabels(config(name), explorer, {}, ['Category:a', tag.value], true)).toEqual({ filterCategoryIds: ['a'], filterTagIds: ['a-tag'] });

  const groups = groupLabels(labels.options, true);
  expect(groups.filter(group => group.filterType === PostFilterType.Tag)).toEqual([expect.objectContaining({ groupName: name, controlType: 'check' })]);
  expect(groups.find(group => group.filterType === PostFilterType.Category)!.labels.map(label => label.label)).toEqual(['a', 'b']);
});

test('names of filters are translated', () => {
  const labels = postSearchToLabels(config(), explorer, { filterCategoryIds: ['a'] }, true, name => `t(${name})`);
  expect(labels.options.map(label => label.label)).toEqual(expect.arrayContaining(['t(a)', 't(new)', 't(tag)']));
});
