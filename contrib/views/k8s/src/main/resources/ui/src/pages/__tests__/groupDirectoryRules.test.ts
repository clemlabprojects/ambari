import { defaultUserSearchFilter, groupDirectoryProblem, groupDirectoryUrlWarning } from '../groupDirectoryRules';

const part = (over: any = {}) => ({
  mode: 'oidc',
  groupDirectory: {
    url: 'ldaps://ipa.example.com:636', bindDn: 'uid=reader,cn=users,dc=example,dc=com', bindPassword: 'pw',
    userBaseDn: 'cn=users,dc=example,dc=com', userSearchFilter: '(uid={0})', groupNameAttribute: '', ...over,
  },
});

describe('the directory for groups at Save', () => {
  it('accepts a complete part, and an ldap:// address with a warning only', () => {
    for (const f of ['url', 'bindDn', 'bindPassword', 'userBaseDn', 'userSearchFilter', 'groupNameAttribute']) {
      expect(groupDirectoryProblem(f, part(), false, false)).toBeUndefined();
    }
    expect(groupDirectoryProblem('url', part({ url: 'ldap://ipa.example.com:389' }), false, false)).toBeUndefined();
    expect(groupDirectoryUrlWarning('ldap://ipa.example.com:389')).toContain('unencrypted');
    expect(groupDirectoryUrlWarning('ldaps://ipa.example.com:636')).toBeUndefined();
  });

  it('refuses a half-filled part, field by field; a stored password counts', () => {
    const half = part({ bindDn: '', bindPassword: '' });
    expect(groupDirectoryProblem('bindDn', half, false, false)).toContain('half-filled');
    expect(groupDirectoryProblem('bindPassword', half, false, false)).toContain('half-filled');
    expect(groupDirectoryProblem('bindPassword', half, true, false)).toBeUndefined();
  });

  it('does not refuse a part whose text fields were all cleared: the server empties it', () => {
    const cleared = part({ url: '', bindDn: '', bindPassword: '', userBaseDn: '', userSearchFilter: '' });
    for (const f of ['url', 'bindDn', 'bindPassword', 'userBaseDn', 'userSearchFilter']) {
      expect(groupDirectoryProblem(f, cleared, true, false)).toBeUndefined();
    }
  });

  it('accepts a part left without a filter: KDPS gives Trino the default of the sign-in mode', () => {
    for (const filter of ['', '  ', undefined]) {
      expect(groupDirectoryProblem('userSearchFilter', part({ userSearchFilter: filter }), false, false)).toBeUndefined();
    }
    expect(defaultUserSearchFilter('oidc')).toBe('(uid={0})');
    expect(defaultUserSearchFilter('ldap')).toBe('(uid={0})');
    expect(defaultUserSearchFilter('none')).toBe('(uid={0})');
    expect(defaultUserSearchFilter('ad')).toBe('(sAMAccountName={0})');
    // Not for "Same directory as sign-in": the sign-in directory still needs its own filter, as before.
    for (const filter of ['', '  ', undefined]) {
      const ticked = { mode: 'ldap', ldap: { url: 'ldaps://l:636', bindDn: 'uid=s', baseDn: 'dc=x',
        userSearchFilter: filter }, groupDirectory: { sameAsSignIn: true } };
      expect(groupDirectoryProblem('sameAsSignIn', ticked, false, true))
        .toBe('The sign-in directory gives nobody groups: it has no its user search filter.');
    }
  });

  it('refuses a filter without {0}, a line break, Trino secret references and another scheme', () => {
    expect(groupDirectoryProblem('userSearchFilter', part({ userSearchFilter: '(objectClass=person)' }), false, false))
      .toContain('{0}');
    expect(groupDirectoryProblem('bindDn', part({ bindDn: 'uid=a\nldap.allow-insecure=true' }), false, false))
      .toContain('line break');
    expect(groupDirectoryProblem('bindPassword', part({ bindPassword: 'x${ENV:HOME}' }), false, false))
      .toContain('${name:key}');
    expect(groupDirectoryProblem('bindPassword', part({ bindPassword: 'a${b}c{{ .x }}' }), false, false)).toBeUndefined();
    expect(groupDirectoryProblem('url', part({ url: 'https://ipa.example.com' }), false, false)).toContain('ldaps://');
  });

  it('checks the sign-in directory when the tick is set', () => {
    const ticked = (ldap: any) => ({ mode: 'ldap', ldap, groupDirectory: { sameAsSignIn: true } });
    const ok = { url: 'ldaps://l:636', bindDn: 'uid=s', baseDn: 'dc=x', userSearchFilter: '(uid={0})' };
    expect(groupDirectoryProblem('sameAsSignIn', ticked(ok), false, true)).toBeUndefined();
    expect(groupDirectoryProblem('sameAsSignIn', ticked(ok), false, false)).toContain('bind password');
    expect(groupDirectoryProblem('sameAsSignIn', ticked({ ...ok, userSearchFilter: '(objectClass=person)' }), false, true))
      .toContain('{0}');
    expect(groupDirectoryProblem('url', { ...ticked(ok), groupDirectory: { sameAsSignIn: true, url: 'x' } }, false, true))
      .toBeUndefined();
  });

  it('refuses, on the tick, what the deploy would refuse in the sign-in directory once lent (review 11, R9-12)', () => {
    const ticked = (ldap: any) => ({ mode: 'ldap', ldap, groupDirectory: { sameAsSignIn: true } });
    const ok = { url: 'ldaps://l:636', bindDn: 'uid=s', baseDn: 'dc=x', userSearchFilter: '(uid={0})' };
    expect(groupDirectoryProblem('sameAsSignIn', ticked({ ...ok, url: 'https://l' }), false, true)).toContain('ldaps://');
    expect(groupDirectoryProblem('sameAsSignIn', ticked({ ...ok, bindDn: 'uid=${ENV:X}' }), false, true))
      .toContain('its bind DN holds ${name:key}');
    expect(groupDirectoryProblem('sameAsSignIn', ticked({ ...ok, baseDn: 'dc=x\ny' }), false, true)).toContain('line break');
  });

  it('a tick hidden by another sign-in mode no longer turns the part\'s own checks off (review 11, R9-12)', () => {
    const hidden = { ...part({ url: 'https://ipa.example.com' }), groupDirectory: { ...part({ url: 'https://ipa.example.com' })
      .groupDirectory, sameAsSignIn: true } };
    expect(groupDirectoryProblem('url', hidden, false, false)).toContain('ldaps://');
    expect(groupDirectoryProblem('sameAsSignIn', hidden, false, false)).toBeUndefined();
  });
});
