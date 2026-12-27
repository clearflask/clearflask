// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import { ArrayProperty, EditorImpl, LinkMultiProperty, LinkProperty, NumberProperty, StringProperty } from './configEditor';

const settle = () => new Promise<void>(resolve => setTimeout(resolve, 20));
const CATEGORIES = ['content', 'categories'];

/** Two categories, each having a status and a tag of its own */
const createEditor = (): EditorImpl => {
  const editor = new EditorImpl(false);
  [0, 1].forEach(i => {
    editor.getPageGroup(CATEGORIES).insert();
    editor.getProperty<StringProperty>([...CATEGORIES, i, 'categoryId']).set(`category${i}`);
    editor.getPageGroup([...CATEGORIES, i, 'workflow', 'statuses']).insert();
    editor.getProperty<StringProperty>([...CATEGORIES, i, 'workflow', 'statuses', 0, 'statusId']).set(`status${i}`);
    editor.getProperty<ArrayProperty>([...CATEGORIES, i, 'tagging', 'tags']).insert();
    editor.getProperty<StringProperty>([...CATEGORIES, i, 'tagging', 'tags', 0, 'tagId']).set(`tag${i}`);
  });
  return editor;
};

test('required link defaults to the first option', () => {
  const editor = createEditor();
  editor.getPage(['github']).set(true);
  expect(editor.getConfig().github!.createWithCategoryId).toBe('category0');
  const empty = new EditorImpl(false);
  empty.getPage(['github']).set(true);
  expect(empty.getConfig().github!.createWithCategoryId).toBeUndefined();
  expect(empty.getProperty(['github', 'createWithCategoryId']).errorMsg).toBe('Required value');
});

test('changing category clears its status and tags', async () => {
  const editor = createEditor();
  editor.getPage(['github']).set(true);
  const category = editor.getProperty<LinkProperty>(['github', 'createWithCategoryId']);
  const status = editor.getProperty<LinkProperty>(['github', 'initialStatusId']);
  const tags = editor.getProperty<LinkMultiProperty>(['github', 'createWithTags']);
  status.set('status0');
  tags.set(new Set(['tag0']));
  await settle();
  expect(status.getOptions().map(o => o.id)).toEqual(['status0']);

  category.set('category0');
  await settle();
  expect(editor.getConfig().github).toMatchObject({ initialStatusId: 'status0', createWithTags: ['tag0'] });

  category.set('category1');
  await settle();
  expect(editor.getConfig().github!.initialStatusId).toBeUndefined();
  expect(editor.getConfig().github!.createWithTags || []).toEqual([]);
  expect(status.errorMsg).toBeUndefined();
  expect(status.getOptions().map(o => o.id)).toEqual(['status1']);
});

test('deleted option of a multi link is reported', async () => {
  const editor = createEditor();
  editor.getPage(['github']).set(true);
  const tags = editor.getProperty<LinkMultiProperty>(['github', 'createWithTags']);
  tags.set(new Set(['tag0']));
  await settle();
  expect(tags.errorMsg).toBeUndefined();
  tags.set(new Set(['tag0', 'deleted']));
  await settle();
  expect(tags.errorMsg).toBe('Option no longer exists');
});

test('page slugs are neither empty nor repeated', async () => {
  const editor = new EditorImpl(false);
  const add = async (name: string) => {
    const pages = editor.getPageGroup(['layout', 'pages']);
    pages.insert();
    await settle();
    const index = pages.getChildPages().length - 1;
    const prop = editor.getProperty<StringProperty>(['layout', 'pages', index, 'name']);
    prop.set(name);
    await settle();
    return index;
  };
  const slug = (index: number) => editor.getConfig().layout.pages[index].slug;
  const home = await add('Home');
  const first = await add('Ideas');
  const second = await add('Ideas');
  const other = await add('アイデア');
  expect([home, first, second, other].map(slug)).toEqual(['', 'ideas', 'ideas-2', `page-${other + 1}`]);

  editor.getProperty<StringProperty>(['layout', 'pages', second, 'name']).set('Roadmap');
  await settle();
  expect(slug(second)).toBe('roadmap');

  const slugProp = editor.getProperty<StringProperty>(['layout', 'pages', second, 'slug']);
  slugProp.set('ideas');
  expect(slugProp.errorMsg).toBe('Already used by another entry');
  editor.getProperty<StringProperty>(['layout', 'pages', second, 'name']).set('Changelog');
  await settle();
  expect(slug(second)).toBe('ideas');
});

test('item of a list is found before the list was read', () => {
  const source = new EditorImpl(false);
  source.getPageGroup(['layout', 'pages']).insert();
  const config = source.getConfig();
  config.layout.pages[0].landing = { links: [{ title: 'one' }, { title: 'two' }] };
  const editor = new EditorImpl(false, config);
  const path = ['layout', 'pages', 0, 'landing', 'links'];
  const keys = [0, 1].map(index => editor.getProperty([...path, index]).key);
  expect(new Set(keys).size).toBe(2);
  const links = editor.getProperty<ArrayProperty>(path);
  expect(links.childProperties!.map(child => child.key)).toEqual(keys);

  editor.getProperty<StringProperty>([...path, 1, 'url']).set('https://example.com');
  expect(editor.getConfig().layout.pages[0].landing!.links[1]).toEqual({ title: 'two', url: 'https://example.com' });
  expect(editor.getProperty([...path, 1]).key).toBe(keys[1]);
});

test('whole numbers and limits are validated', () => {
  const editor = createEditor();
  editor.getPageGroup(['layout', 'pages']).insert();
  editor.getPageGroup(['layout', 'pages', 0, 'panels']).insert();
  const limit = editor.getProperty<NumberProperty>(['layout', 'pages', 0, 'panels', 0, 'search', 'limit']);
  limit.set(-1.5);
  expect(limit.errorMsg).toBe('Must be a whole number');
  limit.set(51);
  expect(limit.errorMsg).toBe('Must be a maximum of 50');
  limit.set(50);
  expect(limit.errorMsg).toBeUndefined();
});
