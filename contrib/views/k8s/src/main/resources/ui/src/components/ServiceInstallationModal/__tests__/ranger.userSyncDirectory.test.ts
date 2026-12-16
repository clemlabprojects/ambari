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
import * as fs from 'fs';
import * as path from 'path';
import { userSyncDirectoryErrors } from '../groupsFromDirectory';

/**
 * The REAL RANGER/service.json: UserSync on with a security profile that gives no directory is said on the UserSync
 * field when leaving Chart Settings, before the server refuses the deploy with the same words.
 */
const def = JSON.parse(fs.readFileSync(
  path.join(__dirname, '../../../../../KDPS/services/RANGER/service.json'), 'utf8'));

const on = { usersync: { enabled: true } };
const ldapNoDirectory = { mode: 'ldap', ldap: { url: 'ldaps://ipa:636', bindDn: 'uid=svc', bindPasswordSet: true,
  baseDn: 'dc=example,dc=com', userSearchFilter: '(uid={0})' }, groupDirectory: {} };

describe('Ranger: UserSync needs a directory from the security profile', () => {
  it('is refused on the UserSync field when the profile gives none', () => {
    const errors = userSyncDirectoryErrors(def, on, 'ipa-ldap', ldapNoDirectory);
    expect(Object.keys(errors)).toEqual(['usersync.enabled']);
    expect(errors['usersync.enabled']).toContain("security profile 'ipa-ldap' gives no directory");
  });

  it('passes with a filled directory for groups', () => {
    const profile = { ...ldapNoDirectory, groupDirectory: { url: 'ldaps://ipa:636', bindDn: 'uid=svc',
      userBaseDn: 'cn=users,dc=example,dc=com', userSearchFilter: '(uid={0})', groupNameAttribute: 'cn' } };
    expect(userSyncDirectoryErrors(def, on, 'ipa-ldap', profile)).toEqual({});
  });

  it("passes with 'Same directory as sign-in' on an LDAP profile", () => {
    const profile = { ...ldapNoDirectory, groupDirectory: { sameAsSignIn: true } };
    expect(userSyncDirectoryErrors(def, on, 'ipa-ldap', profile)).toEqual({});
  });

  it('says nothing while UserSync is off, or for a service without UserSync', () => {
    expect(userSyncDirectoryErrors(def, { usersync: { enabled: false } }, 'ipa-ldap', ldapNoDirectory)).toEqual({});
    expect(userSyncDirectoryErrors({}, on, 'ipa-ldap', ldapNoDirectory)).toEqual({});
  });

  it('reads a value given as a dotted key too', () => {
    expect(Object.keys(userSyncDirectoryErrors(def, { 'usersync.enabled': true }, 'p', null))).toEqual(['usersync.enabled']);
  });
});
