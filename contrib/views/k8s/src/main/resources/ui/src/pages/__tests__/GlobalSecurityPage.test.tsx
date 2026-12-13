/**
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
import React from 'react';
import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';

jest.mock('../../api/client');

import { getSecurityConfig, getSecuritySchema, saveSecurityConfig } from '../../api/client';
import GlobalSecurityPage from '../GlobalSecurityPage';

// The page renders every field of a profile in jsdom and the tests type into several of them: some take about 7 s on a
// developer machine, over jest's 5 s default.
jest.setTimeout(30_000);

/**
 * Saving the security profiles stores what the page sends and may remove what it leaves out, so the page only saves
 * once it has loaded them, and tells the server which ones it showed: a profile created since is never removed.
 */
describe('GlobalSecurityPage', () => {
  const user = userEvent.setup();

  beforeEach(() => {
    jest.clearAllMocks();
    (getSecuritySchema as jest.Mock).mockResolvedValue(undefined);
    (saveSecurityConfig as jest.Mock).mockResolvedValue(undefined);
  });

  const saveButton = () => screen.getByRole('button', { name: /Save/ });

  it('turns saving and deleting off while the profiles have not loaded', async () => {
    (getSecurityConfig as jest.Mock).mockRejectedValue(new Error('The security profiles could not be read'));

    render(<GlobalSecurityPage />);

    expect(await screen.findByText('The security profiles could not be loaded.')).toBeInTheDocument();
    await waitFor(() => expect(saveButton()).toBeDisabled());
    expect(screen.getByRole('button', { name: /Delete profile/ })).toBeDisabled();
    await user.click(saveButton());
    expect(saveSecurityConfig).not.toHaveBeenCalled();
  });

  it('allows saving again once a refresh loads them', async () => {
    (getSecurityConfig as jest.Mock)
      .mockRejectedValueOnce(new Error('The security profiles could not be read'))
      .mockResolvedValue({ defaultProfile: 'corp-ldap', profiles: { 'corp-ldap': { mode: 'ldap' } } });

    render(<GlobalSecurityPage />);
    await screen.findByText('The security profiles could not be loaded.');
    await user.click(screen.getByRole('button', { name: /Refresh/ }));

    await waitFor(() => expect(saveButton()).toBeEnabled());
    expect(screen.queryByText('The security profiles could not be loaded.')).not.toBeInTheDocument();
  });

  it('names the profiles it loaded when it saves', async () => {
    (getSecurityConfig as jest.Mock).mockResolvedValue({
      defaultProfile: 'corp-ldap',
      profiles: { 'corp-ldap': { mode: 'ldap' }, 'ctx-oidc-default': { mode: 'oidc', derivedFromContext: 'default' } },
    });

    render(<GlobalSecurityPage />);
    await waitFor(() => expect(getSecurityConfig).toHaveBeenCalled());
    await waitFor(() => expect(saveButton()).toBeEnabled());
    await user.click(saveButton());

    await waitFor(() => expect(saveSecurityConfig).toHaveBeenCalledTimes(1));
    const payload = (saveSecurityConfig as jest.Mock).mock.calls[0][0];
    expect(payload.loadedProfiles.sort()).toEqual(['corp-ldap', 'ctx-oidc-default']);
    expect(Object.keys(payload.profiles).sort()).toEqual(['corp-ldap', 'ctx-oidc-default']);
    expect(payload.defaultProfile).toBe('corp-ldap');
  });

  it('shows a stored secret as set, never its mask, and leaves it blank so the server keeps it', async () => {
    (getSecuritySchema as jest.Mock).mockResolvedValue({
      properties: [
        { name: 'mode', type: 'select', default: 'none' },
        { name: 'ldap.url', type: 'string', displayName: 'LDAP URL', modes: ['ldap'] },
        { name: 'ldap.bindPassword', type: 'password', displayName: 'Bind password', modes: ['ldap'] },
      ],
    });
    (getSecurityConfig as jest.Mock).mockResolvedValue({
      defaultProfile: 'corp-ldap',
      profiles: { 'corp-ldap': { mode: 'ldap', ldap: { url: 'ldaps://ldap.corp', bindPassword: '********', bindPasswordSet: true } } },
    });

    render(<GlobalSecurityPage />);

    const password = await screen.findByPlaceholderText('Set - leave blank to keep');
    expect(password).toHaveValue('');
    await waitFor(() => expect(saveButton()).toBeEnabled());
    await user.click(saveButton());

    await waitFor(() => expect(saveSecurityConfig).toHaveBeenCalledTimes(1));
    const sent = (saveSecurityConfig as jest.Mock).mock.calls[0][0].profiles['corp-ldap'];
    expect(sent.ldap.url).toBe('ldaps://ldap.corp');
    expect(sent.ldap.bindPassword ?? '').toBe('');
  });
  it('lets the directory for groups of a derived profile be filled, and keeps the profile derived', async () => {
    (getSecuritySchema as jest.Mock).mockResolvedValue({
      properties: [
        { name: 'mode', type: 'select', default: 'none' },
        { name: 'oidc.issuerUrl', type: 'string', displayName: 'Issuer URL', modes: ['oidc'] },
        { name: 'groupDirectory.url', type: 'string', displayName: 'Directory URL', modes: ['none', 'ldap', 'ad', 'oidc'] },
        { name: 'groupDirectory.bindPassword', type: 'password', displayName: 'Bind Password', modes: ['none', 'ldap', 'ad', 'oidc'] },
      ],
    });
    (getSecurityConfig as jest.Mock).mockResolvedValue({
      defaultProfile: 'ctx-oidc-default',
      profiles: {
        'ctx-oidc-default': {
          mode: 'oidc', derivedFromContext: 'default', displayName: 'Ambari-managed cluster (OIDC)',
          oidc: { issuerUrl: 'https://sso.example.com/realms/odp' },
          groupDirectory: { url: 'ldaps://ipa.example.com:636', bindPassword: '********', bindPasswordSet: true },
        },
      },
    });

    render(<GlobalSecurityPage />);

    expect(await screen.findByText("This profile follows the platform context's sign-in settings.")).toBeInTheDocument();
    expect(screen.getByText('Directory for groups (optional)')).toBeInTheDocument();
    const url = await screen.findByDisplayValue('ldaps://ipa.example.com:636');
    expect(screen.getByPlaceholderText('Set - leave blank to keep')).toHaveValue('');
    await user.clear(url);
    await user.type(url, 'ldaps://ipa2.example.com:636');
    await waitFor(() => expect(saveButton()).toBeEnabled());
    await user.click(saveButton());

    await waitFor(() => expect(saveSecurityConfig).toHaveBeenCalledTimes(1));
    const sent = (saveSecurityConfig as jest.Mock).mock.calls[0][0].profiles['ctx-oidc-default'];
    expect(sent.groupDirectory.url).toBe('ldaps://ipa2.example.com:636');
    expect(sent.groupDirectory.bindPassword ?? '').toBe('');
    expect(sent.derivedFromContext).toBe('default');
    expect(sent.displayName).toBe('Ambari-managed cluster (OIDC)');
  });

  const groupSchema = () => ({
    properties: [
      { name: 'mode', type: 'select', default: 'none' },
      { name: 'oidc.issuerUrl', type: 'string', displayName: 'Issuer URL', modes: ['oidc'] },
      { name: 'groupDirectory.url', type: 'string', displayName: 'Directory URL', modes: ['none', 'ldap', 'ad', 'oidc'] },
      { name: 'groupDirectory.bindDn', type: 'string', displayName: 'Bind DN', modes: ['none', 'ldap', 'ad', 'oidc'] },
      { name: 'groupDirectory.bindPassword', type: 'password', displayName: 'Bind Password', modes: ['none', 'ldap', 'ad', 'oidc'] },
      { name: 'groupDirectory.userBaseDn', type: 'string', displayName: 'User Base DN', modes: ['none', 'ldap', 'ad', 'oidc'] },
      { name: 'groupDirectory.userSearchFilter', type: 'string', displayName: 'User Search Filter', modes: ['none', 'ldap', 'ad', 'oidc'] },
      { name: 'groupDirectory.groupNameAttribute', type: 'string', displayName: 'Group Name Attribute', modes: ['none', 'ldap', 'ad', 'oidc'] },
    ],
  });
  const filledProfile = () => ({
    defaultProfile: 'ipa',
    profiles: {
      ipa: {
        mode: 'oidc', oidc: { issuerUrl: 'https://sso.example.com/realms/odp' },
        groupDirectory: {
          url: 'ldaps://ipa.example.com:636', bindDn: 'uid=reader,cn=users,dc=example,dc=com', bindPassword: '********',
          bindPasswordSet: true, userBaseDn: 'cn=users,dc=example,dc=com', userSearchFilter: '(uid={0})',
        },
      },
    },
  });

  it('turns a filter without {0} red at Save and saves nothing', async () => {
    (getSecuritySchema as jest.Mock).mockResolvedValue(groupSchema());
    (getSecurityConfig as jest.Mock).mockResolvedValue(filledProfile());

    render(<GlobalSecurityPage />);
    const filter = await screen.findByDisplayValue('(uid={0})');
    await user.clear(filter);
    await user.type(filter, '(objectClass=person)');
    await waitFor(() => expect(saveButton()).toBeEnabled());
    await user.click(saveButton());

    expect(await screen.findByText(/Must contain \{0\}, the user name/)).toBeInTheDocument();
    expect(saveSecurityConfig).not.toHaveBeenCalled();
  });

  describe('Save with a field in error', () => {
    const scrolled = jest.fn();
    beforeAll(() => { (Element.prototype as any).scrollIntoView = scrolled; });
    beforeEach(() => scrolled.mockClear());
    const line = () => screen.queryByRole('status');

    it('focuses the field in error and names it beside Save, until it is corrected', async () => {
      (getSecuritySchema as jest.Mock).mockResolvedValue(groupSchema());
      (getSecurityConfig as jest.Mock).mockResolvedValue(filledProfile());

      render(<GlobalSecurityPage />);
      const filter = await screen.findByDisplayValue('(uid={0})');
      await user.clear(filter);
      await user.type(filter, '(objectClass=person)');
      await user.click(saveButton()); // the focus goes to the button: Save must bring it back to the field

      await waitFor(() => expect(filter).toHaveFocus());
      expect(scrolled).toHaveBeenCalled();
      expect(line()).toHaveTextContent(/^User Search Filter: must contain \{0\}$/);
      expect(saveSecurityConfig).not.toHaveBeenCalled();

      await user.clear(filter);
      await user.type(filter, '(uid={{0})');
      await waitFor(() => expect(line()).not.toBeInTheDocument());
    });

    it('stays in view with Save while the page scrolls to the field', async () => {
      (getSecuritySchema as jest.Mock).mockResolvedValue(groupSchema());
      (getSecurityConfig as jest.Mock).mockResolvedValue(filledProfile());

      render(<GlobalSecurityPage />);
      const filter = await screen.findByDisplayValue('(uid={0})');
      await user.clear(filter);
      await user.type(filter, '(objectClass=person)');
      await user.click(saveButton());

      await waitFor(() => expect(line()).toBeInTheDocument());
      const header = line()!.closest('.page-header') as HTMLElement;
      expect(header).toContainElement(saveButton());
      expect(header.style.position).toBe('sticky');
      expect(header.style.top).toBe('0px');
    });

    it('leaves the line once another field corrects it: the sign-in directory for "Same directory as sign-in"', async () => {
      (getSecuritySchema as jest.Mock).mockResolvedValue({
        properties: [
          { name: 'mode', type: 'select', default: 'none' },
          { name: 'ldap.url', type: 'string', displayName: 'LDAP URL', modes: ['ldap'] },
          { name: 'ldap.bindDn', type: 'string', displayName: 'LDAP Bind DN', modes: ['ldap'] },
          { name: 'ldap.bindPassword', type: 'password', displayName: 'LDAP Bind Password', modes: ['ldap'] },
          { name: 'ldap.baseDn', type: 'string', displayName: 'LDAP Base DN', modes: ['ldap'] },
          { name: 'ldap.userSearchFilter', type: 'string', displayName: 'LDAP User Search Filter', modes: ['ldap'] },
          { name: 'groupDirectory.sameAsSignIn', type: 'boolean', displayName: 'Same directory as sign-in', modes: ['ldap'] },
          ...groupSchema().properties.filter((p) => p.name.startsWith('groupDirectory.')),
        ],
      });
      (getSecurityConfig as jest.Mock).mockResolvedValue({
        defaultProfile: 'corp',
        profiles: {
          corp: {
            mode: 'ldap',
            ldap: { url: 'ldaps://ldap.example.com:636', bindDn: '', bindPassword: '********', bindPasswordSet: true,
              baseDn: 'dc=example,dc=com', userSearchFilter: '(uid={0})' },
            groupDirectory: { sameAsSignIn: true },
          },
        },
      });

      render(<GlobalSecurityPage />);
      await screen.findByDisplayValue('ldaps://ldap.example.com:636');
      await waitFor(() => expect(saveButton()).toBeEnabled());
      await user.click(saveButton());

      await waitFor(() => expect(line()).toHaveTextContent(
        /^Same directory as sign-in: the sign-in directory gives nobody groups$/));
      expect(saveSecurityConfig).not.toHaveBeenCalled();

      await user.type(document.getElementById('ldap_bindDn') as HTMLElement, 'uid=svc,dc=example,dc=com');
      await waitFor(() => expect(line()).not.toBeInTheDocument());
      await waitFor(() => expect(document.querySelector('.ant-form-item-has-error')).toBeNull());
      await user.click(saveButton());
      await waitFor(() => expect(saveSecurityConfig).toHaveBeenCalledTimes(1));
    });

    it('leaves the line once the part is emptied, its other fields no longer required', async () => {
      (getSecuritySchema as jest.Mock).mockResolvedValue(groupSchema());
      (getSecurityConfig as jest.Mock).mockResolvedValue({
        defaultProfile: 'ipa',
        profiles: { ipa: { mode: 'oidc', oidc: { issuerUrl: 'https://sso.example.com/realms/odp' },
          groupDirectory: { url: 'ldaps://ipa.example.com:636', userSearchFilter: '(uid={0})' } } },
      });

      render(<GlobalSecurityPage />);
      const url = await screen.findByDisplayValue('ldaps://ipa.example.com:636');
      await waitFor(() => expect(saveButton()).toBeEnabled());
      await user.click(saveButton());
      await waitFor(() => expect(line()).toHaveTextContent(
        /^Bind DN: required; Bind Password: required; User Base DN: required$/));

      await user.clear(url);
      await user.clear(screen.getByDisplayValue('(uid={0})'));
      await waitFor(() => expect(line()).not.toBeInTheDocument());
      await waitFor(() => expect(document.querySelector('.ant-form-item-has-error')).toBeNull());
    });

    it('keeps a field the server refused named until its own value changes', async () => {
      (getSecuritySchema as jest.Mock).mockResolvedValue(groupSchema());
      (getSecurityConfig as jest.Mock).mockResolvedValue(filledProfile());
      const refusal: any = new Error("The directory for groups of the security profile 'ipa' cannot be saved.");
      refusal.profile = 'ipa';
      refusal.fields = { 'groupDirectory.bindDn': 'It holds a line break, which no URL, DN or filter holds.' };
      (saveSecurityConfig as jest.Mock).mockRejectedValueOnce(refusal);

      render(<GlobalSecurityPage />);
      const bindDn = await screen.findByDisplayValue('uid=reader,cn=users,dc=example,dc=com');
      await waitFor(() => expect(saveButton()).toBeEnabled());
      await user.click(saveButton());
      await waitFor(() => expect(line()).toHaveTextContent(/^Bind DN: it holds a line break$/));

      // Another field changed: the page's rules cannot tell whether the server's reason still holds.
      await user.type(screen.getByDisplayValue('(uid={0})'), ' ');
      await new Promise((resolve) => setTimeout(resolve, 200));
      expect(line()).toHaveTextContent(/^Bind DN: it holds a line break$/);

      await user.type(bindDn, 'x');
      await waitFor(() => expect(line()).not.toBeInTheDocument());
    });

    it('names several fields, the first three and how many more, and focuses the first on the page', async () => {
      (getSecuritySchema as jest.Mock).mockResolvedValue(groupSchema());
      (getSecurityConfig as jest.Mock).mockResolvedValue(filledProfile());

      render(<GlobalSecurityPage />);
      const url = await screen.findByDisplayValue('ldaps://ipa.example.com:636');
      await user.clear(url);
      await user.type(url, 'https://ipa.example.com');
      await user.clear(screen.getByDisplayValue('uid=reader,cn=users,dc=example,dc=com'));
      await user.clear(screen.getByDisplayValue('cn=users,dc=example,dc=com'));
      const filter = screen.getByDisplayValue('(uid={0})');
      await user.clear(filter);
      await user.type(filter, '(objectClass=person)');
      await user.click(saveButton());

      await waitFor(() => expect(url).toHaveFocus());
      expect(line()).toHaveTextContent(
        'Directory URL: give an ldap:// or ldaps:// address; Bind DN: required; User Base DN: required; and 1 more');
      expect(saveSecurityConfig).not.toHaveBeenCalled();
    });

    it('turns red, focuses and names a field the server refuses at Save', async () => {
      (getSecuritySchema as jest.Mock).mockResolvedValue(groupSchema());
      (getSecurityConfig as jest.Mock).mockResolvedValue(filledProfile());
      const refusal: any = new Error("The directory for groups of the security profile 'ipa' cannot be saved."
        + ' groupDirectory.bindDn: It holds a line break, which no URL, DN or filter holds.');
      refusal.profile = 'ipa';
      refusal.fields = { 'groupDirectory.bindDn': 'It holds a line break, which no URL, DN or filter holds.' };
      (saveSecurityConfig as jest.Mock).mockRejectedValueOnce(refusal);

      render(<GlobalSecurityPage />);
      const bindDn = await screen.findByDisplayValue('uid=reader,cn=users,dc=example,dc=com');
      await waitFor(() => expect(saveButton()).toBeEnabled());
      await user.click(saveButton());

      await waitFor(() => expect(bindDn).toHaveFocus());
      expect(await screen.findByText('It holds a line break, which no URL, DN or filter holds.')).toBeInTheDocument();
      expect(line()).toHaveTextContent(/^Bind DN: it holds a line break$/);
      expect(screen.queryByText(/cannot be saved/)).not.toBeInTheDocument();
    });
  });

  it('saves a part left without a filter, the default shown in the empty field', async () => {
    (getSecuritySchema as jest.Mock).mockResolvedValue(groupSchema());
    const profile = filledProfile();
    (profile.profiles.ipa.groupDirectory as any).userSearchFilter = '';
    (getSecurityConfig as jest.Mock).mockResolvedValue(profile);

    render(<GlobalSecurityPage />);
    const filter = await screen.findByPlaceholderText('(uid={0})');
    expect(filter).toHaveValue('');
    await waitFor(() => expect(saveButton()).toBeEnabled());
    await user.click(saveButton());

    await waitFor(() => expect(saveSecurityConfig).toHaveBeenCalledTimes(1));
    expect(screen.queryByRole('status')).not.toBeInTheDocument();
    expect((saveSecurityConfig as jest.Mock).mock.calls[0][0].profiles.ipa.groupDirectory.userSearchFilter ?? '').toBe('');
  });

  it('shows the Active Directory default in the empty filter of an AD profile', async () => {
    (getSecuritySchema as jest.Mock).mockResolvedValue(groupSchema());
    const profile: any = filledProfile();
    profile.profiles.ipa = { ...profile.profiles.ipa, mode: 'ad', oidc: undefined,
      groupDirectory: { ...profile.profiles.ipa.groupDirectory, userSearchFilter: '' } };
    (getSecurityConfig as jest.Mock).mockResolvedValue(profile);

    render(<GlobalSecurityPage />);
    expect(await screen.findByPlaceholderText('(sAMAccountName={0})')).toHaveValue('');
  });

  it('sends the cleared part as the page has it, every field blank, for the server to empty it', async () => {
    (getSecuritySchema as jest.Mock).mockResolvedValue(groupSchema());
    (getSecurityConfig as jest.Mock).mockResolvedValue(filledProfile());

    render(<GlobalSecurityPage />);
    for (const shown of ['ldaps://ipa.example.com:636', 'uid=reader,cn=users,dc=example,dc=com',
      'cn=users,dc=example,dc=com', '(uid={0})']) {
      await user.clear(await screen.findByDisplayValue(shown));
    }
    await waitFor(() => expect(saveButton()).toBeEnabled());
    await user.click(saveButton());

    await waitFor(() => expect(saveSecurityConfig).toHaveBeenCalledTimes(1));
    const sent = (saveSecurityConfig as jest.Mock).mock.calls[0][0].profiles.ipa;
    expect(sent.groupDirectory.url ?? '').toBe('');
    expect(sent.groupDirectory.userSearchFilter ?? '').toBe('');
    expect(sent.groupDirectory.bindPassword ?? '').toBe('');
  });
});
