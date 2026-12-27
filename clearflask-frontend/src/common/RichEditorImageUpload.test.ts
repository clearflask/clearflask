// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import RichEditorImageUpload from './RichEditorImageUpload';
jest.mock('../app/comps/LogIn', () => () => null);

const blob = (name: string) => name as any as Blob;
const flush = async () => { for (let i = 0; i < 20; i++) await Promise.resolve(); };
const setup = (props = {}, user: any = {}) => {
  const upload = jest.fn();
  const server = {
    getProjectId: () => 'project',
    getStore: () => ({ getState: () => ({ users: { loggedIn: { user } } }) }),
    dispatch: async () => ({ contentUpload: upload }),
    dispatchAdmin: async () => ({ contentUploadAsAdmin: upload }),
  };
  return { upload, component: new RichEditorImageUpload({ server: server as any, ...props }) };
};

beforeEach(() => { jest.useFakeTimers(); });
afterEach(() => { jest.useRealTimers(); });

test.each<{ asAuthorId?: string }>([{}, { asAuthorId: 'author' }])('uploads one image at a time %p', async props => {
  const { upload, component } = setup(props);
  const settle: Array<{ resolve: (value: any) => void, reject: (error: any) => void }> = [];
  upload.mockImplementation(() => new Promise((resolve, reject) => settle.push({ resolve, reject })));
  const results = ['a', 'b', 'c'].map(name => component.uploadImage(blob(name)));
  await flush();
  expect(upload).toHaveBeenCalledTimes(1);

  settle[0].resolve({ url: 'url-a' });
  await expect(results[0]).resolves.toBe('url-a');
  await flush();
  expect(upload).toHaveBeenCalledTimes(2);

  // A failed image does not affect the next one
  settle[1].reject({ status: 415 });
  await expect(results[1]).rejects.toEqual({ status: 415 });
  await flush();
  expect(upload).toHaveBeenCalledTimes(3);
  settle[2].resolve({ url: 'url-c' });
  await expect(results[2]).resolves.toBe('url-c');
  expect(upload.mock.calls.map(call => call[0].body)).toEqual(['a', 'b', 'c']);
});

test('retries when the server is busy', async () => {
  const { upload, component } = setup();
  upload.mockRejectedValueOnce({ status: 503 }).mockResolvedValueOnce({ url: 'url' }).mockRejectedValue({ status: 503 });
  const result = component.uploadImage(blob('a'));
  await flush();
  jest.advanceTimersByTime(3000);
  await expect(result).resolves.toBe('url');

  const failed = component.uploadImage(blob('b'));
  failed.catch(() => { });
  for (let i = 0; i < 2; i++) {
    await flush();
    jest.advanceTimersByTime(3000);
  }
  await expect(failed).rejects.toEqual({ status: 503 });
  expect(upload).toHaveBeenCalledTimes(5);
});

test('an upload that never finishes does not block the next one', async () => {
  const { upload, component } = setup();
  upload.mockReturnValueOnce(new Promise(() => { })).mockResolvedValueOnce({ url: 'url' });
  component.uploadImage(blob('a'));
  const next = component.uploadImage(blob('b'));
  await flush();
  expect(upload).toHaveBeenCalledTimes(1);
  jest.advanceTimersByTime(30000);
  await expect(next).resolves.toBe('url');
});

test('every image waits for the sign in and fails when it is dismissed', async () => {
  const { upload, component } = setup({}, null);
  component.setState = jest.fn();
  upload.mockResolvedValue({ url: 'url' });
  const logIn = () => (component.render() as any).props.children.props;

  const uploaded = [component.uploadImage(blob('a')), component.uploadImage(blob('b'))];
  await flush();
  expect(upload).not.toHaveBeenCalled();
  logIn().onLoggedInAndClose();
  await expect(Promise.all(uploaded)).resolves.toEqual(['url', 'url']);

  const dismissed = [component.uploadImage(blob('c')), component.uploadImage(blob('d'))];
  logIn().onClose();
  for (const result of dismissed) await expect(result).rejects.toContain('Sign in');
  expect(upload).toHaveBeenCalledTimes(2);
});
