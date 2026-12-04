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

import {
  sectionOf, tierOf, kdcFieldShown, principalWithRealm, principalWithoutRealm, discoveredValues,
} from '../contextSections';

describe('the sections of the Platform Contexts dialog', () => {
  it('keeps everything about one subject together', () => {
    expect(sectionOf('kerberos')).toBe('kerberos');
    expect(['hive', 'hadoop'].map(sectionOf)).toEqual(['hive', 'hive']);
    expect(['ozone', 'polaris'].map(sectionOf)).toEqual(['storage', 'storage']);
    expect(sectionOf('oidc')).toBe('sso');
  });

  it('gives a capability it does not know a section of its own', () => {
    expect(sectionOf('acme-lineage')).toBe('other');
  });
});

describe('where a field is shown in its section', () => {
  it('folds a discovered value as an override on a CDP or remote context only', () => {
    expect(tierOf('hive', 'metastoreUri', 'CDP')).toBe('override');
    expect(tierOf('hive', 'metastoreUri', 'REMOTE')).toBe('override');
    expect(tierOf('hive', 'metastoreUri', 'EXTERNAL')).toBe('main');
    expect(tierOf('kerberos', 'realm', 'CDP')).toBe('override');
  });

  it('keeps open what nothing can discover: accounts, secrets and the sign-on provider', () => {
    expect(tierOf('kerberos', 'kdcAdminPrincipal', 'CDP')).toBe('main');
    expect(tierOf('oidc', 'issuerUrl', 'CDP')).toBe('main');
    expect(tierOf('acme', 'apiToken', 'CDP', true)).toBe('main');
  });

  it('folds rarely needed settings as advanced whatever the kind', () => {
    expect(tierOf('kerberos', 'krb5Conf', 'EXTERNAL')).toBe('advanced');
    expect(tierOf('ranger', 'caCert', 'CDP')).toBe('advanced');
    expect(tierOf('hadoop', 'coreSiteXml', 'EXTERNAL')).toBe('advanced');
  });
});

describe('the KDC account fields', () => {
  it('shows the Active Directory fields for Active Directory only', () => {
    expect(kdcFieldShown('kdcLdapUrl', 'active-directory', '')).toBe(true);
    expect(kdcFieldShown('kdcLdapUrl', 'ipa', '')).toBe(false);
    expect(kdcFieldShown('kdcContainerDn', undefined, undefined)).toBe(false);
  });

  it('shows no account field while no KDC type is chosen', () => {
    expect(kdcFieldShown('kdcAdminPrincipal', 'none', '')).toBe(false);
    expect(kdcFieldShown('kdcAdminPassword', undefined, '')).toBe(false);
    expect(kdcFieldShown('kdcAdminPrincipal', 'mit-kdc', '')).toBe(true);
    expect(kdcFieldShown('kdcType', undefined, undefined)).toBe(true);
  });

  it('asks for the CA certificate for FreeIPA only, and keeps it open on a CDP context', () => {
    expect(kdcFieldShown('kdcCaCert', 'ipa', '')).toBe(true);
    expect(kdcFieldShown('kdcCaCert', 'mit-kdc', '')).toBe(false);
    expect(tierOf('kerberos', 'kdcCaCert', 'CDP')).toBe('main');
  });

  it('never hides a field that holds a value', () => {
    expect(kdcFieldShown('kdcLdapUrl', 'ipa', 'ldaps://dc01')).toBe(true);
  });
});

describe('the KDC account and its realm', () => {
  const REALM = 'DEV01.HADOOP.CLEMLAB.COM';

  it('is shown without the realm of the context, whatever the case it was saved in', () => {
    expect(principalWithoutRealm(`admin@${REALM}`, REALM)).toBe('admin');
    expect(principalWithoutRealm('admin@dev01.hadoop.clemlab.com', REALM)).toBe('admin');
    expect(principalWithoutRealm('admin@OTHER.REALM', REALM)).toBe('admin@OTHER.REALM');
    expect(principalWithoutRealm('admin@X', undefined)).toBe('admin@X');
    expect(principalWithoutRealm(undefined, REALM)).toBeUndefined();
  });

  it('is saved in the realm of the context when none is typed', () => {
    expect(principalWithRealm(' admin ', REALM)).toBe(`admin@${REALM}`);
  });

  it('is saved with the realm in the case of the context when only the case differs', () => {
    expect(principalWithRealm('admin@dev01.hadoop.clemlab.com', REALM)).toBe(`admin@${REALM}`);
  });

  it('keeps another realm, an empty value and an unknown realm as they are', () => {
    expect(principalWithRealm('cm-kdc@CORP.EXAMPLE.COM', REALM)).toBe('cm-kdc@CORP.EXAMPLE.COM');
    expect(principalWithRealm('', REALM)).toBe('');
    expect(principalWithRealm('admin', undefined)).toBe('admin');
    expect(principalWithRealm(undefined, REALM)).toBeUndefined();
  });
});

describe('the discovered values of a context', () => {
  it('are listed by section, without the long and internal ones', () => {
    const found = discoveredValues({
      'hive.metastoreUri': 'thrift://hms:9083',
      'kerberos.realm': 'EXAMPLE.COM',
      'kerberos.krb5Conf': '[libdefaults]',
      'kerberos.enabled': 'true',
      'ranger.rangerUrl': '',
      noDot: 'x',
    });

    expect(found).toEqual([
      { section: 'hive', capability: 'hive', name: 'metastoreUri', value: 'thrift://hms:9083' },
      { section: 'kerberos', capability: 'kerberos', name: 'realm', value: 'EXAMPLE.COM' },
    ]);
    expect(discoveredValues(undefined)).toEqual([]);
  });
});
