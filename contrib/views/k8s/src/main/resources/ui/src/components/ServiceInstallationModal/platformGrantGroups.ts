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

import { getAtStr, setAtStr } from './bindings';

/**
 * The fields a definition's platformGrants reads groups of people from (`platformGrants.groups.<input>.field`). They
 * are kept out of the chart values, so Upgrade/Config could not show them: the wizard fills them with the groups the
 * last deploy chose, and always sends them, an emptied one included. The server takes the field as sent: emptied means
 * nobody (refused where the groups are required); only a deploy without the wizard keeps the last groups.
 */
export function platformGrantGroupFields(def: any): { input: string; field: string }[] {
  const groups = def?.platformGrants?.groups;
  if (!groups || typeof groups !== 'object') return [];
  return Object.entries(groups)
    .map(([input, decl]: [string, any]) => ({ input, field: String(decl?.field || '') }))
    .filter((g) => g.field !== '');
}

const blank = (v: unknown) => v === undefined || v === null || (typeof v === 'string' && v.trim() === '');

/** Upgrade/Config: each group field left blank shows the groups the last deploy chose (input -> groups). */
export function seedPlatformGrantGroups(def: any, form: any, recorded: Record<string, string[]> | undefined): void {
  for (const { input, field } of platformGrantGroupFields(def)) {
    // A field the definition fills from the release's values (`seed: false`) is never refilled from the record:
    // emptied there, it would come back.
    if (def?.platformGrants?.groups?.[input]?.seed === false) continue;
    const groups = recorded?.[input];
    if (blank(getAtStr(form, field)) && Array.isArray(groups) && groups.length > 0) {
      setAtStr(form, field, groups.join(', '));
    }
  }
}

/** The form values of a deploy with every group field present: an emptied field is sent as '', never left out. */
export function withPlatformGrantGroupFields(def: any, formValues: Record<string, any>): Record<string, any> {
  for (const { field } of platformGrantGroupFields(def)) {
    const v = getAtStr(formValues, field);
    if (v === undefined || v === null) setAtStr(formValues, field, '');
  }
  return formValues;
}
