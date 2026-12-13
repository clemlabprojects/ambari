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
 * Options recorded with the release (`recordWithRelease` in service.json). The server records each one as the last
 * deploy carrying the form left it, and a redeploy without the form keeps it. They are kept out of the chart values,
 * so Upgrade/Config could not show them: the wizard fills them from the record, so that sending the form back
 * changes nothing the operator did not change (unticking one there unticks it).
 */
export function recordedOptionFields(fields: any[] | undefined): string[] {
  const out: string[] = [];
  const walk = (list: any[]) => {
    for (const f of list || []) {
      if (!f || typeof f !== 'object') continue;
      if (Array.isArray(f.fields)) walk(f.fields);
      if (f.recordWithRelease && f.name && !out.includes(f.name)) out.push(f.name);
    }
  };
  walk(fields || []);
  return out;
}

/** Upgrade/Config: each option the release records shows the recorded value; one it does not record keeps its default. */
export function seedRecordedOptions(fields: any[] | undefined, form: any,
  recorded: Record<string, boolean> | undefined): void {
  for (const name of recordedOptionFields(fields)) {
    const v = recorded?.[name];
    if (typeof v === 'boolean') setAtStr(form, name, v);
  }
}

/** Why an option is greyed for this user on this context, or undefined when the user may tick it. */
export function configurationRightReason(field: any, who: { canConfigure: boolean; rangerAdminStored: boolean }):
  string | undefined {
  if (field?.configurationRightWhen !== 'storedRangerAdmin') return undefined;
  if (who.canConfigure || !who.rangerAdminStored) return undefined;
  return 'Only a KDPS administrator can change this on this platform context: KDPS would act with the Ranger'
    + ' administrator the context stores.';
}

/**
 * The form with the options a user may not change greyed (`configurationRightWhen`), each saying why instead of its
 * help. The server refuses the same change from that user; the value already recorded is kept as it is.
 */
export function withConfigurationRightLocks(fields: any[] | undefined,
  who: { canConfigure: boolean; rangerAdminStored: boolean }): any[] | undefined {
  if (!Array.isArray(fields)) return fields;
  const map = (list: any[]): any[] => {
    let changed = false;
    const out = list.map((f) => {
      if (!f || typeof f !== 'object') return f;
      let next = f;
      if (Array.isArray(f.fields)) {
        const inner = map(f.fields);
        if (inner !== f.fields) next = { ...next, fields: inner };
      }
      const reason = configurationRightReason(f, who);
      if (reason) next = { ...next, disabled: true, help: reason };
      if (next !== f) changed = true;
      return next;
    });
    return changed ? out : list;
  };
  return map(fields);
}

/** What the wizard knows of the chosen platform context, for {@link applicabilityReason}. */
export interface ContextFacts {
  name?: string;
  kind?: string;
  resolvedFields?: Record<string, any>;
  /** Fields Ambari could not be asked for just now (not "not set"). */
  unreadFields?: string[];
}

/** The context's Polaris fields the `managedPolarisWithOneRealm` rule reads. */
const POLARIS_FIELDS = ['polaris.restUri', 'polaris.realms'];

/**
 * Whether the context's Polaris could not be read at this moment (Ambari did not answer): the option is then greyed
 * saying so, and never unticked for it (review 16, R11-8).
 */
function polarisUnread(field: any, ctx: ContextFacts | null | undefined): boolean {
  if (field?.applicableWhen !== 'managedPolarisWithOneRealm' || !ctx) return false;
  const managed = !ctx.kind || String(ctx.kind).toUpperCase() === 'MANAGED';
  return managed && (ctx.unreadFields || []).some((f) => POLARIS_FIELDS.includes(f));
}

/**
 * Why an option is greyed because what it changes cannot be changed on this platform context (`applicableWhen` in
 * service.json), or undefined when it can. `managedPolarisWithOneRealm`: KDPS turns Polaris's realm header requirement
 * off on the Polaris of the cluster this Ambari manages only, while it serves one realm, and only when the catalog uses
 * the context's Polaris (the REST URI the context gives, not one typed for another Polaris). The server records such an
 * option unticked when it changed nothing.
 */
export function applicabilityReason(field: any, ctx: ContextFacts | null | undefined, form: any): string | undefined {
  if (field?.applicableWhen !== 'managedPolarisWithOneRealm' || !ctx) return undefined;
  const managed = !ctx.kind || String(ctx.kind).toUpperCase() === 'MANAGED';
  if (!managed) {
    return `Only for the Polaris of the cluster this Ambari manages. On the platform context '${ctx.name ?? ''}', set`
      + ' polaris.realm-context.require-header=false on its Polaris yourself (possible with one realm only).';
  }
  if (polarisUnread(field, ctx)) {
    return 'The Polaris of the platform context could not be read just now (Ambari did not answer), so whether this'
      + ' can apply is not known: the box keeps its value. Open the wizard again to read it.';
  }
  const rest = String(ctx.resolvedFields?.['polaris.restUri'] ?? '').trim();
  if (!rest) return 'The platform context has no Polaris.';
  const realms = String(ctx.resolvedFields?.['polaris.realms'] ?? '').split(',').map((r) => r.trim()).filter(Boolean);
  if (realms.length > 1) {
    return `Polaris serves several realms (${realms.join(', ')}): the realm header is what tells them apart, so it`
      + ' stays required.';
  }
  const strip = (u: string) => u.replace(/\/+$/, '').toLowerCase();
  const typed = String(getAtStr(form, 'icebergCatalog.restUri') ?? '').trim();
  if (typed && strip(typed) !== strip(rest)) {
    return 'The Polaris REST catalog URI is not the platform context\'s: KDPS changes nothing on another Polaris.'
      + ' Turn its realm header requirement off there yourself.';
  }
  return undefined;
}

/** The form with each option that cannot act on this platform context greyed, saying why instead of its help. */
export function withApplicabilityLocks(fields: any[] | undefined, ctx: ContextFacts | null | undefined, form: any):
  any[] | undefined {
  if (!Array.isArray(fields)) return fields;
  const map = (list: any[]): any[] => {
    let changed = false;
    const out = list.map((f) => {
      if (!f || typeof f !== 'object') return f;
      let next = f;
      if (Array.isArray(f.fields)) {
        const inner = map(f.fields);
        if (inner !== f.fields) next = { ...next, fields: inner };
      }
      const reason = applicabilityReason(f, ctx, form);
      if (reason) next = { ...next, disabled: true, help: reason };
      if (next !== f) changed = true;
      return next;
    });
    return changed ? out : list;
  };
  return map(fields);
}

/**
 * The names of the options {@link withApplicabilityLocks} greys because they cannot act on this context, to untick them
 * in the form; not one greyed only because the context's Polaris could not be read just now.
 */
export function inapplicableOptions(fields: any[] | undefined, ctx: ContextFacts | null | undefined, form: any): string[] {
  const out: string[] = [];
  const walk = (list: any[]) => {
    for (const f of list || []) {
      if (!f || typeof f !== 'object') continue;
      if (Array.isArray(f.fields)) walk(f.fields);
      if (f.name && applicabilityReason(f, ctx, form) && !polarisUnread(f, ctx)) out.push(f.name);
    }
  };
  walk(fields || []);
  return out;
}
