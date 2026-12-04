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

/*
 * How the Platform Contexts dialog lays out its fields: which section a capability's fields go to, which of them stay
 * open, and which are folded away as overrides of a discovered value or as advanced settings. Layout only: the fields,
 * their form names and what is saved are the same whatever these rules say.
 */

export type SectionKey = 'connection' | 'kerberos' | 'ranger' | 'atlas' | 'hive' | 'sso' | 'storage' | 'other';

/** The sections in the order the dialog lists them. */
export const SECTIONS: Array<{ key: SectionKey; label: string }> = [
  { key: 'connection', label: 'Connection' },
  { key: 'kerberos', label: 'Kerberos' },
  { key: 'ranger', label: 'Ranger' },
  { key: 'atlas', label: 'Atlas' },
  { key: 'hive', label: 'Hive' },
  { key: 'sso', label: 'Single sign-on' },
  { key: 'storage', label: 'Storage and Iceberg' },
  { key: 'other', label: 'Other' },
];

const SECTION_OF_CAPABILITY: Record<string, SectionKey> = {
  remoteconfig: 'connection',
  kerberos: 'kerberos',
  ranger: 'ranger',
  atlas: 'atlas',
  atlasTags: 'atlas',
  hive: 'hive',
  hadoop: 'hive',
  oidc: 'sso',
  ozone: 'storage',
  polaris: 'storage',
};

/** The section a capability's fields are shown in; a capability this file does not know goes to "Other". */
export const sectionOf = (capability: string): SectionKey => SECTION_OF_CAPABILITY[capability] || 'other';

/**
 * main: open in its section. override: on a context that discovers its values (CDP, remote Ambari), a field that only
 * replaces what was discovered. advanced: rarely needed, whatever the kind.
 */
export type Tier = 'main' | 'override' | 'advanced';

const ADVANCED: Record<string, string[]> = {
  kerberos: ['krb5Conf', 'kdcEncryptionTypes', 'kdcAdminServerHost'],
  ranger: ['caCert', 'auditSolrEnabled', 'auditSolrUrls', 'auditSolrZookeepers', 'auditSolrCollection',
    'auditHdfsEnabled', 'auditHdfsDir'],
  atlas: ['atlasRangerServiceName'],
  hive: ['hs2JdbcUrl', 'scheme', 'transportMode', 'rangerServiceName', 'clientPrincipal'],
  hadoop: ['coreSiteXml', 'hdfsSiteXml', 'hiveSiteXml'],
  oidc: ['adminRealm', 'verifyTls', 'principalDomain'],
  ozone: ['s3Region', 's3PathStyleAccess', 'omServiceId'],
  polaris: ['managementUri', 'realm', 'realmHeaderName', 'realmHeaderRequired', 'authType', 'tlsEnabled'],
};

/** What a discovering context cannot find out and the operator therefore types: accounts, and the sign-on provider. */
const TYPED_ON_DISCOVERING: Record<string, string[]> = {
  kerberos: ['kdcType', 'kdcAdminPrincipal', 'kdcAdminPassword', 'kdcLdapUrl', 'kdcContainerDn', 'kdcCaCert'],
  oidc: ['issuerUrl', 'realm', 'adminClientId', 'adminClientSecret'],
  ozone: ['s3AccessKeyId', 's3SecretKey'],
  polaris: ['adminUsername', 'adminPassword'],
};

/** True for the kinds that read their values from Cloudera Manager or a remote Ambari. */
export const discovers = (kind: string | undefined): boolean => kind === 'CDP' || kind === 'REMOTE';

/** Where a field is shown inside its section. A secret is never folded as an override: nothing discovers it. */
export const tierOf = (capability: string, name: string, kind: string | undefined, secret?: boolean): Tier => {
  if ((ADVANCED[capability] || []).includes(name)) {
    return 'advanced';
  }
  if (!discovers(kind) || secret || (TYPED_ON_DISCOVERING[capability] || []).includes(name)) {
    return 'main';
  }
  return 'override';
};

const filled = (value: unknown): boolean => value !== undefined && value !== null && value !== '';

/**
 * Whether a Kerberos KDC-account field is relevant to the chosen KDC type. A field that holds a value is always
 * shown, so nothing saved is ever hidden.
 */
export const kdcFieldShown = (name: string, kdcType: string | undefined, value: unknown): boolean => {
  if (filled(value)) {
    return true;
  }
  const account = filled(kdcType) && kdcType !== 'none';
  switch (name) {
    case 'kdcAdminPrincipal':
    case 'kdcAdminPassword':
    case 'kdcEncryptionTypes':
      return account;
    case 'kdcLdapUrl':
    case 'kdcContainerDn':
      return kdcType === 'active-directory';
    case 'kdcAdminServerHost':
      return kdcType === 'ipa' || kdcType === 'mit-kdc';
    case 'kdcCaCert':
      return kdcType === 'ipa';
    default:
      return true;
  }
};

/** The account as the dialog shows it: without its realm when that is the context's realm, whatever its case. */
export const principalWithoutRealm = (principal: unknown, realm: string | undefined): unknown => {
  if (typeof principal !== 'string' || !realm) {
    return principal;
  }
  const at = principal.lastIndexOf('@');
  if (at > 0 && principal.slice(at + 1).toLowerCase() === realm.toLowerCase()) {
    return principal.slice(0, at);
  }
  return principal;
};

/**
 * The account as it is saved: with the context's realm when none was typed, and with the realm in the context's own
 * case when the one typed differs only by case (a KDC looks a realm up case-sensitively). A different realm is kept
 * as typed.
 */
export const principalWithRealm = (typed: unknown, realm: string | undefined): unknown => {
  if (typeof typed !== 'string') {
    return typed;
  }
  const value = typed.trim();
  if (!value || !realm) {
    return value;
  }
  const at = value.lastIndexOf('@');
  if (at < 0) {
    return `${value}@${realm}`;
  }
  if (value.slice(at + 1).toLowerCase() === realm.toLowerCase()) {
    return `${value.slice(0, at)}@${realm}`;
  }
  return value;
};

/** A discovered value as the dialog lists it: the section it belongs to and the capability field it is. */
export interface DiscoveredValue {
  section: SectionKey;
  capability: string;
  name: string;
  value: string;
}

/** Long or internal resolved fields that are not worth a line in the dialog. */
const NOT_LISTED = new Set(['kerberos.krb5Conf', 'kerberos.enabled', 'remoteconfig.autoConfigureRemote',
  'atlasTags.rangerUrl']);

/** The resolved fields of a context ("capability.name" to value), by section, in the order they were resolved. */
export const discoveredValues = (resolvedFields: Record<string, unknown> | undefined): DiscoveredValue[] => {
  const out: DiscoveredValue[] = [];
  for (const [key, value] of Object.entries(resolvedFields || {})) {
    const dot = key.indexOf('.');
    if (dot <= 0 || NOT_LISTED.has(key) || !filled(value)) {
      continue;
    }
    const capability = key.slice(0, dot);
    out.push({ section: sectionOf(capability), capability, name: key.slice(dot + 1), value: String(value) });
  }
  return out;
};
