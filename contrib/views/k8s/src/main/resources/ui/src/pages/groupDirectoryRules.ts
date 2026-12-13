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

// What the Global Security page refuses in a profile's "Directory for groups", field by field, at Save (the same
// rules as the server's GroupDirectoryProvider.saveProblems). A part left with every field but the password blank is
// not refused: the server empties it, and deletes its stored password.

const blank = (v: unknown) => v === undefined || v === null || String(v).trim() === '';

/** Trino's secrets syntax: Trino always replaces it when it reads the file, and it cannot be escaped. */
const SECRET_REFERENCE = /\$\{[a-zA-Z][a-zA-Z0-9_-]*:[^}]+\}/;

const TEXT_FIELDS = ['url', 'bindDn', 'userBaseDn', 'userSearchFilter', 'groupNameAttribute'];
const REQUIRED = ['url', 'bindDn', 'userBaseDn'];

/**
 * The user search filter KDPS gives Trino when the part's field is left empty (GroupDirectoryProvider#userSearchFilter,
 * where it is applied): shown as the field's placeholder. Not given to the sign-in directory lent with "Same directory
 * as sign-in", which needs its own filter.
 */
export function defaultUserSearchFilter(mode: unknown): string {
  return String(mode ?? '').toLowerCase() === 'ad' ? '(sAMAccountName={0})' : '(uid={0})';
}

/** Why a value cannot be written in Trino's group provider file, or undefined. Never quotes the value. */
export function valueProblem(v: unknown): string | undefined {
  if (blank(v)) return undefined;
  const s = String(v);
  if (/[\r\n\0]/.test(s)) return 'It holds a line break, which no URL, DN or filter holds.';
  if (SECRET_REFERENCE.test(s)) {
    return 'It holds ${name:key}, which Trino replaces with a secret of that name when it reads the file and cannot'
      + ' be told not to.';
  }
  return undefined;
}

/**
 * The reason a field of the part is refused at Save, or undefined.
 *
 * @param field          the part's field (`url`, `bindDn`, `bindPassword`, `userBaseDn`, `userSearchFilter`,
 *                       `groupNameAttribute`, `sameAsSignIn`)
 * @param profile        the form's values for the profile (`groupDirectory`, `ldap`, `mode`)
 * @param passwordStored whether the part's bind password is stored (sent blank, it is kept)
 * @param signInPasswordStored whether the sign-in bind password is stored
 */
export function groupDirectoryProblem(field: string, profile: any, passwordStored: boolean,
  signInPasswordStored: boolean): string | undefined {
  const part = profile?.groupDirectory || {};
  // The tick counts with an LDAP sign-in only: hidden by another mode, it no longer turns the part's own checks off.
  const ticked = !!part.sameAsSignIn && profile?.mode === 'ldap';
  if (field === 'sameAsSignIn') {
    if (!ticked) return undefined;
    const l = profile?.ldap || {};
    const gaps: string[] = [];
    if (blank(l.url)) gaps.push('its URL');
    if (blank(l.bindDn)) gaps.push('its bind DN');
    if (blank(l.bindPassword) && !signInPasswordStored) gaps.push('its bind password');
    if (blank(l.baseDn)) gaps.push('its base DN');
    // No default here: the default filter is for the part's own field only.
    if (blank(l.userSearchFilter)) gaps.push('its user search filter');
    if (gaps.length) return `The sign-in directory gives nobody groups: it has no ${gaps.join(', ')}.`;
    if (!String(l.userSearchFilter).includes('{0}')) {
      return 'The sign-in directory gives nobody groups: its user search filter does not contain {0}, the user name:'
        + ' Trino could give a person someone else\'s groups.';
    }
    // What the deploy refuses in the directory once lent (the same rules as the part's own fields).
    if (!/^ldaps?:\/\//i.test(String(l.url).trim())) {
      return 'The sign-in directory gives nobody groups: it has no ldap:// or ldaps:// address, the only ones Trino\'s'
        + ' group provider reads.';
    }
    for (const [name, value] of [['URL', l.url], ['bind DN', l.bindDn], ['bind password', l.bindPassword],
      ['base DN', l.baseDn], ['user search filter', l.userSearchFilter], ['group attribute', l.groupRdnAttribute]]) {
      const bad = valueProblem(value);
      if (bad) return `The sign-in directory gives nobody groups: its ${name} ${bad.replace(/^It /, '')}`;
    }
    return undefined;
  }
  if (ticked) return undefined;
  const filled = TEXT_FIELDS.some((f) => !blank(part[f]));
  if (!filled) return undefined;
  const value = part[field];
  if (REQUIRED.includes(field) && blank(value)) return 'Required: a half-filled directory gives nobody groups.';
  if (field === 'bindPassword' && blank(value) && !passwordStored) {
    return 'Required: a half-filled directory gives nobody groups.';
  }
  const bad = valueProblem(value);
  if (bad) return bad;
  if (field === 'url' && !/^ldaps?:\/\//i.test(String(value).trim())) {
    return 'Give an ldap:// or ldaps:// address: Trino\'s group provider reads no other.';
  }
  if (field === 'userSearchFilter' && !blank(value) && !String(value).includes('{0}')) {
    return 'Must contain {0}, the user name, e.g. (uid={0}): without it Trino could give a person someone else\'s'
      + ' groups.';
  }
  return undefined;
}

/** A warning, not a refusal, for the URL field: what an ldap:// address means with Trino 484. */
export function groupDirectoryUrlWarning(url: unknown): string | undefined {
  return !blank(url) && /^ldap:\/\//i.test(String(url).trim())
    ? 'Trino sends the bind password unencrypted to an ldap:// address (it does not use StartTLS).'
    : undefined;
}
