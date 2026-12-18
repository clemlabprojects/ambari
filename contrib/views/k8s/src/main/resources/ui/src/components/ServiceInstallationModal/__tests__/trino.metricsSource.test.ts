import * as fs from 'fs';
import * as path from 'path';
import { buildVarContext, applyBindingTargets } from '../bindings';
import { needsOneOfErrors } from '../requiredUnless';

/**
 * "Metrics for autoscaling" of the Trino wizard, against the REAL service.json: the platform's monitoring (the
 * kube-prometheus-stack on Kubernetes, the built-in monitoring on OpenShift), a Prometheus of the release (the chart's
 * own server, with no kube-prometheus-stack, operator or ServiceMonitor), or an existing Prometheus. Offered on both
 * platforms.
 */
const svc = JSON.parse(
  fs.readFileSync(path.join(__dirname, '../../../../../KDPS/services/TRINO/service.json'), 'utf8'),
);
const BINDINGS = svc.bindings.filter((b: any) => ['keda-triggers', 'keda-triggers-openshift',
  'keda-trigger-auth-openshift', 'service-monitor-enable', 'service-monitor-label', 'prometheus-of-release'].includes(b.name));

const form = (mode: string | undefined, extra: any = {}) => ({
  releaseName: 'sales', nameOverride: 'trino', namespace: 'analytics',
  monitoring: { namespace: 'monitoring', release: 'kube-prometheus-stack', ...(mode ? { mode } : {}), ...extra },
  keda: { namespace: 'keda-system' },
  serviceMonitor: { enabled: true, interval: '30s' },
  jmx: { port: '5556' },
  requiredWorkers: { window: '5m', threshold: '1' },
  queuedQueries: { threshold: '5', activation: '1' },
  runningQueries: { threshold: '5', activation: '1' },
  heap: { threshold: '80', activation: '50' },
});

const build = (platform: string, mode: string | undefined, extra: any = {}) => {
  const f = form(mode, extra);
  const varCtx = buildVarContext(svc.variables, f, {}, {}, platform);
  const values: any = { server: { keda: { enabled: true, triggers: [] } } };
  applyBindingTargets(values, BINDINGS, {}, f, 'sales', varCtx);
  return values;
};
const addresses = (values: any) => [...new Set(values.server.keda.triggers.map((t: any) => t.metadata.serverAddress))];
const RELEASE_PROMETHEUS = 'http://sales-trino-prometheus.analytics.svc:9090';

describe('Trino metrics for autoscaling', () => {
  it.each(['kubernetes', 'openshift'])('a Prometheus of this release on %s: the chart deploys it and KEDA reads it', (platform) => {
    const v = build(platform, 'release');
    expect(v.prometheus).toEqual({ enabled: true, metricsPort: 5556,
      // Kubernetes: the namespace KEDA is installed in, from the wizard. OpenShift: the chart's default.
      ...(platform === 'kubernetes' ? { networkPolicy: { kedaNamespaces: ['keda-system'] } } : {}) });
    expect(v.server.keda.triggers).toHaveLength(4);
    expect(addresses(v)).toEqual([RELEASE_PROMETHEUS]);
    // No token: the server has none, a NetworkPolicy keeps everything but KEDA out.
    for (const t of v.server.keda.triggers) expect(t.authenticationRef).toBeUndefined();
    expect(v.server.keda.triggerAuthentication).toBeUndefined();
    // No ServiceMonitor: real booleans, since a text "false" is true to Helm.
    // The form's own switch too: the chart merges a role's setting over it, and a role's false loses to a true.
    expect(v.serviceMonitor.enabled).toBe(false);
    expect(v.serviceMonitor.coordinator.enabled).toBe(false);
    expect(v.serviceMonitor.worker.enabled).toBe(false);
  });

  it.each(['kubernetes', 'openshift'])('an existing Prometheus on %s: KEDA reads the address given, without a token', (platform) => {
    const v = build(platform, 'url', { url: 'http://prometheus.shared.svc:9090' });
    expect(v.prometheus).toBeUndefined();
    expect(addresses(v)).toEqual(['http://prometheus.shared.svc:9090']);
    expect(v.server.keda.triggers).toHaveLength(4);
    expect(v.server.keda.triggerAuthentication).toBeUndefined();
  });

  it.each([['default'], [undefined]])('the platform\'s monitoring on Kubernetes (mode %s): the kube-prometheus-stack, as before', (mode) => {
    const v = build('kubernetes', mode as any);
    expect(v.prometheus).toBeUndefined();
    expect(addresses(v)).toEqual(['http://kube-prometheus-stack-prometheus.monitoring.svc:9090']);
    expect(v.serviceMonitor.coordinator.enabled).toBe(true);
    expect(v.server.keda.triggerAuthentication).toBeUndefined();
  });

  it.each([['default'], [undefined]])('the platform\'s monitoring on OpenShift (mode %s): the built-in monitoring with its token, as before', (mode) => {
    const v = build('openshift', mode as any);
    expect(v.prometheus).toBeUndefined();
    expect(addresses(v)).toEqual(['https://thanos-querier.openshift-monitoring.svc:9091']);
    expect(v.server.keda.triggers).toHaveLength(4);
    for (const t of v.server.keda.triggers) expect(t.authenticationRef.name).toBe('sales-trino-keda-auth');
    expect(v.server.keda.triggerAuthentication.enabled).toBeTruthy();
    expect(v.serviceMonitor.coordinator.enabled).toBe(true);
  });

  it('the same queries serve every source: they filter on the labels the release\'s Prometheus adds', () => {
    const queries = (v: any) => v.server.keda.triggers.map((t: any) => t.metadata.query);
    expect(queries(build('kubernetes', 'release'))).toEqual(queries(build('kubernetes', 'default')));
    expect(queries(build('kubernetes', 'release'))[0]).toContain('service="sales-trino"');
    expect(queries(build('kubernetes', 'release'))[1]).toContain('namespace="analytics"');
  });

  it('the kube-prometheus-stack is not installed with a source the operator chose', () => {
    expect(svc.dependencies['kube-prometheus-stack'].skipWhenValueIn).toMatchObject({
      path: 'monitoring.mode', values: ['release', 'url'] });
  });

  it('an existing Prometheus needs its address at Chart Settings', () => {
    expect(Object.keys(needsOneOfErrors(svc.form, form('url'), {}))).toEqual(['monitoring.mode']);
    expect(needsOneOfErrors(svc.form, form('url', { url: 'http://p.svc:9090' }), {})).toEqual({});
    expect(needsOneOfErrors(svc.form, form('release'), {})).toEqual({});
    expect(needsOneOfErrors(svc.form, form('default'), {})).toEqual({});
  });

  it('the choice is offered on both platforms, with the chart that carries the server', () => {
    const group = svc.form.find((f: any) => f.name === 'metricsSource');
    expect(group.capability).toBeUndefined();
    expect(group.fields[0].options.map((o: any) => o.value)).toEqual(['default', 'release', 'url']);
    const [major, minor, patch] = svc.version.split('.').map(Number);
    expect([major, minor]).toEqual([1, 44]);
    expect(patch).toBeGreaterThanOrEqual(9);
  });

  describe('publishing the release\'s Prometheus', () => {
    const published = { prometheus: { ingress: { enabled: true, host: 'prom.example.com' } }, ingress: { ingressClassName: 'nginx' } };
    const fields = svc.form.find((g: any) => g.name === 'metricsSource').fields;
    const field = (name: string) => fields.find((f: any) => f.name === name);

    it('is off by default and offered with a Prometheus of this release only', () => {
      expect(field('prometheus.ingress.enabled').defaultValue).toBe(false);
      expect(field('prometheus.ingress.enabled').condition).toEqual({ field: 'monitoring.mode', value: 'release' });
      expect(field('prometheus.ingress.host').condition).toEqual({ field: 'prometheus.ingress.enabled', value: true });
    });

    it('on Kubernetes the Ingress takes the ingress class of the wizard', () => {
      const f = { ...form('release'), ...published };
      const values: any = {};
      applyBindingTargets(values, BINDINGS, {}, f, 'sales', buildVarContext(svc.variables, f, {}, {}, 'kubernetes'));
      expect(values.prometheus.ingress).toEqual({ className: 'nginx' });
    });

    it('on OpenShift it is a Route: no class', () => {
      const f = { ...form('release'), ...published };
      const values: any = {};
      applyBindingTargets(values, BINDINGS, {}, f, 'sales', buildVarContext(svc.variables, f, {}, {}, 'openshift'));
      expect(values.prometheus.ingress).toBeUndefined();
    });

    it.each([['switched off', 'release', { enabled: false, host: 'prom.example.com' }],
      ['with another source of metrics', 'default', { enabled: true, host: 'prom.example.com' }]])(
      'nothing is set %s', (_case, mode, ingress) => {
        const f = { ...form(mode), prometheus: { ingress }, ingress: { ingressClassName: 'nginx' } };
        const values: any = {};
        applyBindingTargets(values, BINDINGS, {}, f, 'sales', buildVarContext(svc.variables, f, {}, {}, 'kubernetes'));
        expect(values.prometheus?.ingress).toBeUndefined();
      });

    it('Chart Settings asks for the hostname when the switch is on', () => {
      const on = { monitoring: { mode: 'release' }, prometheus: { ingress: { enabled: true, host: '' } } };
      expect(needsOneOfErrors(svc.form, on, {})['prometheus.ingress.enabled']).toMatch(/no hostname is given/);
      expect(needsOneOfErrors(svc.form, { ...on, prometheus: { ingress: { enabled: true, host: 'prom.example.com' } } }, {}))
        .toEqual({});
      expect(needsOneOfErrors(svc.form, { ...on, prometheus: { ingress: { enabled: false } } }, {})).toEqual({});
    });
  });
});
