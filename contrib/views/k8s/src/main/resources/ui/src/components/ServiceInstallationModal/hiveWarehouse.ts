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
import { getAtStr } from './bindings';

/**
 * Why a Hive warehouse location cannot become a url resource of Hive's Ranger service, or null when it can: the same
 * rule as the server's (CommandService#hiveUrlProblem and StorageLocation#parse): a fully qualified location KDPS gives
 * storage rights on, not the root or a directory right under it, without a wildcard, a space or '..'.
 */
export function hiveUrlProblem(raw: unknown): string | null {
  const loc = String(raw ?? '').trim().replace(/\/+$/, '');
  if (!loc) return 'the context names none';
  if (!loc.includes('://')) return 'it is not a fully qualified location';
  if (/\.\.|\*|\?|\{| /.test(loc)) return "it holds a wildcard, a space or '..'";
  const sep = loc.indexOf('://');
  const scheme = loc.substring(0, sep).toLowerCase();
  const rest = loc.substring(sep + 3);
  const trim = (s: string) => s.replace(/^\/+/, '').replace(/\/+$/, '').replace(/\/{2,}/g, '/');
  const ozoneName = /^[a-z0-9][a-z0-9.-]{2,62}$/;
  switch (scheme) {
    case 'hdfs':
    case 'viewfs': {
      const path = trim(rest.indexOf('/') < 0 ? '/' : rest.substring(rest.indexOf('/')));
      if (!path) return 'it is not an absolute path';
      if (path.split('/').length < 2) return 'it is too close to the root to grant';
      return null;
    }
    case 'ofs': {
      const parts = trim(rest).split('/');
      if (parts.length < 3) return 'it names no volume and bucket';
      return ozoneName.test(parts[1]) && ozoneName.test(parts[2]) ? null : 'its volume or bucket is not an Ozone name';
    }
    case 'o3fs': {
      const slash = rest.indexOf('/');
      const names = (slash < 0 ? rest : rest.substring(0, slash)).split('.');
      if (names.length < 2) return 'it names no bucket and volume';
      return ozoneName.test(names[1]) && ozoneName.test(names[0]) ? null : 'its volume or bucket is not an Ozone name';
    }
    default:
      return `it is reached through ${scheme}://, where KDPS gives no Ranger rights`;
  }
}

const WAREHOUSES: Array<[string, string, string]> = [
  ['hive.warehouseDir', 'managed tables', 'hive-site/hive.metastore.warehouse.dir'],
  ['hive.externalWarehouseDir', 'external tables', 'hive-site/hive.metastore.warehouse.external.dir'],
];

type HiveContext = { name?: string; kind?: string; resolvedFields?: Record<string, any> } | null | undefined;

/** The Hive write option of the definition (`ranger.hiveGrant` `writeWhen`) when it is ticked with the catalog on. */
function tickedWriteOption(def: any, ctx: HiveContext, values: any): { when: string; label: string } | undefined {
  const op = (def?.platformOps || []).find((o: any) => o?.op === 'ranger.hiveGrant');
  const when = op?.writeWhen;
  if (!when || !ctx || !Array.isArray(op?.warehouseUrlAccesses) || op.warehouseUrlAccesses.length === 0) return undefined;
  if (String(getAtStr(values, when)) !== 'true') return undefined;
  if (op.when && String(getAtStr(values, op.when)) !== 'true') return undefined;
  const find = (list: any[]): any => {
    for (const f of list || []) {
      if (f?.name === when) return f;
      const inner = Array.isArray(f?.fields) ? find(f.fields) : undefined;
      if (inner) return inner;
    }
    return undefined;
  };
  return { when, label: String(find(def?.form)?.label || when) };
}

const isManaged = (ctx: HiveContext) => !ctx?.kind || String(ctx.kind).toUpperCase() === 'MANAGED';

/**
 * The Chart Settings errors of the definition's Hive write option (`ranger.hiveGrant` `writeWhen`), by field name:
 * ticked while the Hive catalog is on, each warehouse location the platform context names must be one KDPS can give a
 * write right on in Hive's Ranger service, or Trino could not create tables there (the metastore checks that right on
 * the location). A location the context does not name is not checked (the server gives no right on it either, and
 * {@link hiveWriteWarnings} says so). The text names the box and its step, since it is also shown at the Deploy click,
 * and where the location is corrected: Hive's own setting in Ambari on the managed cluster, the context otherwise.
 */
export function hiveWriteErrors(def: any, ctx: HiveContext, values: any): Record<string, string> {
  const option = tickedWriteOption(def, ctx, values);
  if (!option) return {};
  const managed = isManaged(ctx);
  const problems: string[] = [];
  const settings: string[] = [];
  for (const [field, what, setting] of WAREHOUSES) {
    const loc = String(ctx?.resolvedFields?.[field] ?? '').trim().replace(/\/+$/, '');
    if (!loc) continue;
    const problem = hiveUrlProblem(loc);
    if (problem) {
      problems.push(`'${loc}' (${what}): ${problem}`);
      settings.push(managed ? setting : field);
    }
  }
  if (problems.length === 0) return {};
  const where = managed
    ? `in Hive's configuration in Ambari (${settings.join(', ')})`
    : `on the platform context '${ctx?.name ?? ''}' (${settings.join(', ')})`;
  return {
    [option.when]: `Trino could not create tables in Hive: KDPS cannot give it a write right on the warehouse location of the`
      + ` platform context '${ctx?.name ?? ''}' ${problems.join('; ')}. Untick '${option.label}' (Chart Settings step),`
      + ` or correct that location ${where}.`,
  };
}

/**
 * What the operator is told under the ticked Hive write option, by field name, when the platform context names no
 * warehouse location (or not both): KDPS then gives Trino no write right on a location (the server says the same in
 * the step's log). Not a refusal: the box can stay ticked.
 */
export function hiveWriteWarnings(def: any, ctx: HiveContext, values: any): Record<string, string> {
  const option = tickedWriteOption(def, ctx, values);
  if (!option) return {};
  const managed = isManaged(ctx);
  const missing = WAREHOUSES.filter(([field]) => !String(ctx?.resolvedFields?.[field] ?? '').trim());
  if (missing.length === 0) return {};
  const names = missing.map(([field, what, setting]) => `${what} (${managed ? setting : field})`).join(' or ');
  return {
    [option.when]: `The platform context '${ctx?.name ?? ''}' names no Hive warehouse location for ${names}: no write`
      + ' right will be given on a location, and Hive refuses a table or a partition that names its location.'
      + (managed ? " Set it in Hive's configuration in Ambari" : ' Name it on the platform context')
      + ' and deploy again to have it given.',
  };
}

/** The form with each field of `warnings` showing its warning instead of its help (an error, if any, wins). */
export function withFieldWarnings(fields: any[] | undefined, warnings: Record<string, string>): any[] | undefined {
  if (!Array.isArray(fields) || Object.keys(warnings).length === 0) return fields;
  const map = (list: any[]): any[] => list.map((f) => {
    if (!f || typeof f !== 'object') return f;
    let next = f;
    if (Array.isArray(f.fields)) next = { ...next, fields: map(f.fields) };
    if (f.name && warnings[f.name]) next = { ...next, warning: warnings[f.name] };
    return next;
  });
  return map(fields);
}

/** The form with each field of `errors` shown red with its error instead of its help. */
export function withFieldErrors(fields: any[] | undefined, errors: Record<string, string>): any[] | undefined {
  if (!Array.isArray(fields) || Object.keys(errors).length === 0) return fields;
  const map = (list: any[]): any[] => list.map((f) => {
    if (!f || typeof f !== 'object') return f;
    let next = f;
    if (Array.isArray(f.fields)) next = { ...next, fields: map(f.fields) };
    if (f.name && errors[f.name]) next = { ...next, error: errors[f.name] };
    return next;
  });
  return map(fields);
}
