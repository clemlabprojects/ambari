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
import { applyFormDefaults, buildChartValues } from '../chartValues';
import { hostWithSuffix, sharedCertificateHosts } from '../extraIngressHosts';
import { buildIngressTlsPayload, keptCertificateExtraHostProblem } from '../ingressTls';

const def = JSON.parse(fs.readFileSync(
    path.join(__dirname, '../../../../../KDPS/services/OPENMETADATA/service.json'), 'utf8'));

const NGINX = 'nginx.ingress.kubernetes.io/';
const WHITELIST = 'haproxy.router.openshift.io/ip_whitelist';

function formValues(extra: any = {}) {
  const form: any = {};
  applyFormDefaults(def.form, form);
  Object.assign(form, { releaseName: 'om', namespace: 'om-ns' });
  form.ingress = { ...form.ingress, enabled: true, host: 'om.apps.example.com' };
  form.dependencies = { ...form.dependencies, enabled: true };
  form.airflowIngress = { enabled: true, ...extra };
  return form;
}

function chartValues(form: any, platform = 'kubernetes') {
  return buildChartValues({
    form: def.form, bindings: def.bindings, variables: def.variables, formValues: form,
    platform, chartVersion: def.version, retiredValues: def.retiredValues,
  });
}

describe('OpenMetadata: Airflow UI exposure', () => {
  it('shows the options only under the switch, which is off by default', () => {
    const group = def.form.find((g: any) => g.name === 'ingestionConfig');
    const names = group.fields.map((f: any) => f.name);
    const at = names.indexOf('airflowIngress.enabled');
    expect(group.fields[at].defaultValue).toBe(false);
    expect(names[at + 1]).toBe('airflowIngressConfig');
    expect(group.fields[at + 1].condition).toEqual({ field: 'airflowIngress.enabled', value: true });
    expect(group.fields[at + 1].fields.map((f: any) => f.name)).toEqual([
      'airflowIngress.host', 'airflowIngress.className', 'airflowIngress.tlsSecret',
      'airflowIngress.route.ipWhitelist', 'airflowIngressTuning']);
  });

  it('sends the switch alone when every option is left blank, and no longer the Airflow chart\'s own Ingress', () => {
    const form = formValues();
    form.dependencies.airflow = { ...form.dependencies.airflow, ingress: { enabled: true } };
    const values = chartValues(form);
    expect(values.airflowIngress.enabled).toBe(true);
    for (const key of ['host', 'className', 'tlsSecret', 'annotations']) expect(values.airflowIngress[key]).toBeUndefined();
    expect(values.dependencies.airflow.ingress?.enabled).toBeUndefined();
  });

  it('sends hostname, class and Secret as chart values and the rest as annotations', () => {
    const values = chartValues(formValues({
      host: 'flows.apps.example.com', className: 'nginx-internal', tlsSecret: 'flows-tls',
      route: { ipWhitelist: '10.0.0.0/8' }, tuning: { proxyReadTimeout: '900', proxyBodySize: '64m' },
    }));
    expect(values.airflowIngress).toMatchObject({
      enabled: true, host: 'flows.apps.example.com', className: 'nginx-internal', tlsSecret: 'flows-tls',
      // Strings, numbers included: Kubernetes refuses an annotation that is not one.
      annotations: { [WHITELIST]: '10.0.0.0/8', [`${NGINX}proxy-read-timeout`]: '900', [`${NGINX}proxy-body-size`]: '64m' },
    });
    expect(values.airflowIngress.route?.ipWhitelist).toBeUndefined();
    expect(values.airflowIngress.tuning?.proxyReadTimeout).toBeUndefined();
  });

  it('leaves the ingress class out on OpenShift', () => {
    const values = chartValues(formValues({ className: 'nginx' }), 'openshift');
    expect(values.airflowIngress.className).toBeUndefined();
  });
});

describe('hostnames sharing the ingress certificate', () => {
  const DEFS = def.extraIngressHosts;

  it('derives the Airflow hostname like the chart', () => {
    expect(hostWithSuffix('om.apps.example.com', '-airflow')).toBe('om-airflow.apps.example.com');
    expect(hostWithSuffix('om', '-airflow')).toBe('om-airflow');
    expect(sharedCertificateHosts(DEFS, formValues())).toEqual([{ label: 'Airflow UI', host: 'om-airflow.apps.example.com' }]);
    expect(sharedCertificateHosts(DEFS, formValues({ host: 'flows.example.com' }))[0].host).toBe('flows.example.com');
  });

  it('shares nothing when Airflow is not exposed, has a Secret of its own, or the Ingress is off', () => {
    expect(sharedCertificateHosts(DEFS, formValues({ enabled: false }))).toEqual([]);
    expect(sharedCertificateHosts(DEFS, formValues({ tlsSecret: 'flows-tls' }))).toEqual([]);
    const noAirflow = formValues();
    noAirflow.dependencies.enabled = false;
    expect(sharedCertificateHosts(DEFS, noAirflow)).toEqual([]);
    const noIngress = formValues();
    noIngress.ingress.enabled = false;
    expect(sharedCertificateHosts(DEFS, noIngress)).toEqual([]);
    expect(sharedCertificateHosts(undefined, formValues())).toEqual([]);
  });

  it('adds the hostname to a certificate KDPS signs, next to the Service names', () => {
    const form = formValues();
    form.ingress.tlsMode = 'signedByAmbariCA';
    const hosts = sharedCertificateHosts(DEFS, form).map((h) => h.host);
    expect(buildIngressTlsPayload(form, hosts).ingressTlsSelfSign?.extraSans).toEqual([
      'om.om-ns.svc', 'om.om-ns.svc.cluster.local', 'om-airflow.apps.example.com']);
    expect(buildIngressTlsPayload(form).ingressTlsSelfSign?.extraSans).toBeUndefined();
  });

  it('adds the hostname to a certificate cert-manager issues', () => {
    const form = formValues();
    form.ingress.tlsMode = 'signedByClusterIssuer';
    form.ingress.certManager = { issuerName: 'corp-ca' };
    const payload = buildIngressTlsPayload(form, ['om-airflow.apps.example.com']);
    expect(payload.ingressTlsCertManager?.ingressHost).toBe('om.apps.example.com');
    expect(payload.ingressTlsCertManager?.extraSans).toEqual(['om-airflow.apps.example.com']);
  });

  it('refuses to keep a certificate that does not name the Airflow hostname', () => {
    const form = formValues();
    form.ingress.tlsMode = 'keepCurrent';
    form.ingress.tls = [{ secretName: 'om-ingress-tls', hosts: ['om.apps.example.com'] }];
    const hosts = sharedCertificateHosts(DEFS, form);
    const current = { mode: 'signedByCompanyCA', origin: 'Company CA', secretName: 'om-ingress-tls', sans: ['om.apps.example.com'] };
    const problem = keptCertificateExtraHostProblem(form, current, hosts);
    expect(problem).toContain('om-airflow.apps.example.com (Airflow UI)');
    expect(problem).toContain('om-ns/om-ingress-tls');
    expect(keptCertificateExtraHostProblem(form, { ...current, sans: ['*.apps.example.com'] }, hosts)).toBeNull();
    expect(keptCertificateExtraHostProblem(form, { ...current, sans: ['om.apps.example.com', 'om-airflow.apps.example.com'] }, hosts)).toBeNull();
    expect(keptCertificateExtraHostProblem(form, current, [])).toBeNull();
    expect(keptCertificateExtraHostProblem(form, null, hosts)).toBeNull();
  });
});
