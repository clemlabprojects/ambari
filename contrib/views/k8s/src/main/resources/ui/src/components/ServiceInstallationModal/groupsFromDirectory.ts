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

/**
 * Options the wizard keeps ticked, and greys, because the release takes people's groups from a directory
 * (`lockedOnWhen: "groupsFromDirectory"` in service.json): Trino's 'Enable internal HTTPS'. Trino reads the directory's
 * settings from a file KDPS adds to its configuration folder, and the Trino chart makes that folder read-only unless
 * internal HTTPS is on (its ConfigMap instead of an emptyDir): the coordinator would not start. The server refuses
 * the same deploy (GroupDirectoryProvider#configDirProblem) when a request does not come from this form.
 */

/** A security profile as the wizard lists it (masked secrets, `...Set` flags). */
export interface ProfileForGroups {
  mode?: string;
  ldap?: { url?: string; bindDn?: string; bindPassword?: string; bindPasswordSet?: boolean; baseDn?: string;
    userSearchFilter?: string };
  groupDirectory?: { url?: string; bindDn?: string; userBaseDn?: string; userSearchFilter?: string;
    groupNameAttribute?: string; sameAsSignIn?: boolean };
}

const filled = (v: unknown) => String(v ?? '').trim() !== '';

/**
 * Where the profile gives Trino its groups from, as the server decides it (GroupDirectoryProvider#select): its
 * 'Directory for groups' when filled (the Global Security page saves no half-filled one), or its sign-in directory
 * when that part has 'Same directory as sign-in' and the profile signs in with LDAP through a bind account, a base DN
 * and a filter holding {0}; undefined for none.
 */
export function groupDirectoryOf(profile: ProfileForGroups | null | undefined): 'part' | 'signIn' | undefined {
  if (!profile) return undefined;
  const part = profile.groupDirectory || {};
  if (part.sameAsSignIn && String(profile.mode || '').toLowerCase() === 'ldap') {
    const l = profile.ldap || {};
    const usable = filled(l.url) && filled(l.bindDn) && (filled(l.bindPassword) || !!l.bindPasswordSet)
      && filled(l.baseDn) && filled(l.userSearchFilter) && String(l.userSearchFilter).includes('{0}');
    return usable ? 'signIn' : undefined;
  }
  return [part.url, part.bindDn, part.userBaseDn, part.userSearchFilter, part.groupNameAttribute].some(filled)
    ? 'part' : undefined;
}

/** Why the field is kept ticked and greyed for this profile, or undefined when the operator may change it. */
export function lockedOnReason(field: any, profileName: string | undefined,
  profile: ProfileForGroups | null | undefined): string | undefined {
  if (field?.lockedOnWhen !== 'groupsFromDirectory') return undefined;
  const from = groupDirectoryOf(profile);
  if (!from) return undefined;
  return `Kept on: needed when groups come from a directory. The security profile '${profileName ?? ''}' gives Trino`
    + ` ${from === 'signIn' ? 'its sign-in directory' : 'a directory for groups'}, whose settings Trino reads from a`
    + ' file in its configuration folder, and that folder is read-only without internal HTTPS: the coordinator would'
    + ' not start.';
}

/** The form with each such field greyed, saying why under it. */
export function withLockedOnLocks(fields: any[] | undefined, profileName: string | undefined,
  profile: ProfileForGroups | null | undefined): any[] | undefined {
  if (!Array.isArray(fields) || !groupDirectoryOf(profile)) return fields;
  const map = (list: any[]): any[] => {
    let changed = false;
    const out = list.map((f) => {
      if (!f || typeof f !== 'object') return f;
      let next = f;
      if (Array.isArray(f.fields)) {
        const inner = map(f.fields);
        if (inner !== f.fields) next = { ...next, fields: inner };
      }
      const reason = lockedOnReason(f, profileName, profile);
      if (reason) next = { ...next, disabled: true, notice: reason };
      if (next !== f) changed = true;
      return next;
    });
    return changed ? out : list;
  };
  return map(fields);
}

/** The names of the fields {@link withLockedOnLocks} greys, to tick them in the form. */
export function lockedOnFields(fields: any[] | undefined, profileName: string | undefined,
  profile: ProfileForGroups | null | undefined): string[] {
  const out: string[] = [];
  const walk = (list: any[]) => {
    for (const f of list || []) {
      if (!f || typeof f !== 'object') continue;
      if (Array.isArray(f.fields)) walk(f.fields);
      if (f.name && lockedOnReason(f, profileName, profile)) out.push(f.name);
    }
  };
  walk(fields || []);
  return out;
}

/**
 * Ranger UserSync reads users and groups from the same directory (`rangerUserSync` in service.json, RangerUserSyncDirectory
 * on the server): with UserSync on and a security profile that gives none, the server refuses the deploy. Said on the
 * UserSync field when leaving Chart Settings, with the server's words, before any operation starts.
 */
export function userSyncDirectoryErrors(def: any, values: any, profileName: string | undefined,
  profile: ProfileForGroups | null | undefined): Record<string, string> {
  const spec = def?.rangerUserSync;
  if (!spec) return {};
  const field = String(spec.enabledValue || 'usersync.enabled');
  const nested = field.split('.').reduce((o: any, k: string) => (o == null ? undefined : o[k]), values);
  const on = nested !== undefined ? nested : values?.[field];
  if (on !== true && String(on).toLowerCase() !== 'true') return {};
  if (groupDirectoryOf(profile)) return {};
  return {
    [field]: `UserSync is on, but the security profile${profileName ? ` '${profileName}'` : ''} gives no directory to`
      + " read users and groups from: fill its 'Directory for groups', or tick 'Same directory as sign-in' on an LDAP"
      + " profile (General Info step, or 'Upgrade – General' in Upgrade / Config, Security Profile), or turn UserSync"
      + ' off.',
  };
}
