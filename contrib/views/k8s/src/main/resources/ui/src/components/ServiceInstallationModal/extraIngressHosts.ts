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

/** A further hostname a release exposes next to its main Ingress (service.json `extraIngressHosts`). */
export interface ExtraIngressHostDef {
  /** What is served there, in the operator's words (e.g. "Airflow UI"). */
  label?: string;
  /** Form switches that must all be on for the hostname to be exposed. */
  enabledFields?: string[];
  /** Form field holding the hostname; blank stands for the main hostname with `defaultHostSuffix`. */
  hostField?: string;
  /** Form field naming a TLS Secret of its own; set, the hostname does not share the main certificate. */
  tlsSecretField?: string;
  /** Added to the first label of the main hostname when `hostField` is blank ("-airflow"). */
  defaultHostSuffix?: string;
}

/** An exposed further hostname that shares the certificate of the main Ingress. */
export interface ExtraIngressHost {
  label: string;
  host: string;
}

const text = (v: unknown): string => (v == null ? '' : String(v).trim());

/** `host` with `suffix` added to its first label: om.example.com and "-airflow" give om-airflow.example.com. */
export function hostWithSuffix(host: string, suffix: string): string {
  const name = text(host);
  if (!name || !suffix) return '';
  const dot = name.indexOf('.');
  return dot < 0 ? `${name}${suffix}` : `${name.slice(0, dot)}${suffix}${name.slice(dot)}`;
}

/**
 * The further hostnames the form exposes on the certificate of the main Ingress: every `extraIngressHosts` entry whose
 * switches are all on, that names no TLS Secret of its own, and whose hostname is known (typed, or derived from the
 * main hostname as the chart derives it). None while the main Ingress is off: there is no certificate to share.
 *
 * @param defs the service definition's `extraIngressHosts`
 * @param form the wizard's form values
 */
export function sharedCertificateHosts(defs: unknown, form: any): ExtraIngressHost[] {
  if (!Array.isArray(defs) || form?.ingress?.enabled !== true) return [];
  const main = text(form?.ingress?.host);
  const hosts: ExtraIngressHost[] = [];
  for (const def of defs as ExtraIngressHostDef[]) {
    if (!def || (def.enabledFields || []).some((f) => getAtStr(form, f) !== true)) continue;
    if (def.tlsSecretField && text(getAtStr(form, def.tlsSecretField)) !== '') continue;
    const host = text(def.hostField ? getAtStr(form, def.hostField) : '') || hostWithSuffix(main, def.defaultHostSuffix || '');
    if (!host || host.toLowerCase() === main.toLowerCase()) continue;
    if (hosts.some((h) => h.host.toLowerCase() === host.toLowerCase())) continue;
    hosts.push({ label: text(def.label) || host, host });
  }
  return hosts;
}
