import * as fs from 'fs';
import * as path from 'path';
import { groupDirectoryOf, lockedOnFields, lockedOnReason, withLockedOnLocks } from '../groupsFromDirectory';

/**
 * Owner's decision after a cluster test (2026-12-13): a Trino release that takes groups from a directory needs internal
 * HTTPS, since KDPS's group file is mounted inside the coordinator's configuration folder and the chart makes that
 * folder writable (an emptyDir) only with internal HTTPS on. The wizard keeps 'Enable internal HTTPS' ticked and
 * greyed then, with the reason; otherwise the operator may change it as before.
 */
const def = JSON.parse(fs.readFileSync(
  path.join(__dirname, '../../../../../KDPS/services/TRINO/service.json'), 'utf8'));

const withPart = { mode: 'oidc', groupDirectory: { url: 'ldaps://ipa.example.com:636', bindDn: 'uid=g', userBaseDn: 'cn=users',
  userSearchFilter: '(uid={0})' } };
const signIn = (over: any = {}) => ({ mode: 'ldap', groupDirectory: { sameAsSignIn: true },
  ldap: { url: 'ldaps://ipa:636', bindDn: 'uid=b', bindPasswordSet: true, baseDn: 'cn=users', userSearchFilter: '(uid={0})',
    ...over } });

function find(fields: any[], name: string): any {
  for (const f of fields || []) {
    if (f?.name === name) return f;
    const inner = Array.isArray(f?.fields) ? find(f.fields, name) : undefined;
    if (inner) return inner;
  }
  return undefined;
}

describe('internal HTTPS when groups come from a directory', () => {
  it('only Trino\'s "Enable internal HTTPS" is locked that way', () => {
    expect(find(def.form, 'tls.https.enabled').lockedOnWhen).toBe('groupsFromDirectory');
    expect(lockedOnFields(def.form, 'ipa', withPart)).toEqual(['tls.https.enabled']);
  });

  it('a filled directory for groups, or the ticked sign-in directory, gives one, as the server decides', () => {
    expect(groupDirectoryOf(withPart)).toBe('part');
    expect(groupDirectoryOf(signIn())).toBe('signIn');
    expect(groupDirectoryOf(signIn({ userSearchFilter: '(objectClass=person)' }))).toBeUndefined();
    // The default filter is the part's only: the sign-in directory without a filter of its own is not lent.
    expect(groupDirectoryOf(signIn({ userSearchFilter: '' }))).toBeUndefined();
    expect(groupDirectoryOf(signIn({ userSearchFilter: undefined }))).toBeUndefined();
    expect(groupDirectoryOf(signIn({ bindPasswordSet: false }))).toBeUndefined();
    expect(groupDirectoryOf({ ...signIn(), mode: 'oidc' })).toBeUndefined();
    expect(groupDirectoryOf({ mode: 'oidc' })).toBeUndefined();
    expect(groupDirectoryOf(undefined)).toBeUndefined();
  });

  it('greys the box with the reason when the chosen profile gives a directory, never otherwise', () => {
    const locked = find(withLockedOnLocks(def.form, 'ipa', withPart)!, 'tls.https.enabled');
    expect(locked.disabled).toBe(true);
    expect(locked.notice).toContain('needed when groups come from a directory');
    expect(locked.notice).toContain("'ipa'");
    expect(lockedOnReason(find(def.form, 'tls.https.enabled'), 'corp', signIn())).toContain('its sign-in directory');
    expect(withLockedOnLocks(def.form, 'plain', { mode: 'oidc' })).toBe(def.form);
    expect(withLockedOnLocks(def.form, undefined, undefined)).toBe(def.form);
    expect(lockedOnFields(def.form, 'plain', { mode: 'oidc' })).toEqual([]);
  });
});
