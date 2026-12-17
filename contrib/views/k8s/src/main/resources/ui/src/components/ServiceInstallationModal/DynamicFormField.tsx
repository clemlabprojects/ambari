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

import React from 'react';
import { discoveredFieldValue } from './discoveredFieldValue';
import { Card, Checkbox, Collapse, Form, Input, InputNumber, Select, Switch, Tag, Tooltip, Typography, message } from 'antd';
import type { FormField, ExternalAuthTargetFormField } from '../../types/ServiceTypes';
import ServiceSelect from './ServiceSelect';
import TrinoCatalogSelect from './TrinoCatalogSelect';
import ExternalAuthTargetField from './ExternalAuthTargetField';
import { ResolvedContextValuesContext, useIsContextLinked, useResolvedContextValue } from './ExternalAuthTargetsContext';
import { fieldCapabilityAvailable, useCapabilities } from './capabilities';
import { FieldSyncContext, UpgradeModeContext } from './fieldSync';
import { monitoringFieldsFromDiscovery, parseDiscoveryChoice } from './discovery';
import OpenShiftMonitoringNotice from './OpenShiftMonitoringNotice';
import { resourceCheckError } from './resourceChecks';
import { conditionMet, requiredUnlessAnyError } from './requiredUnless';
import { MoreHelpIcon, fieldNotes, moreHelpTooltip } from './moreHelp';
import { patternRules } from '../../utils/nameRules';
import type { Rule } from 'antd/lib/form';
import { ApiOutlined } from '@ant-design/icons';
import { pickServicePort } from '../../utils/servicePort';

const { Option } = Select;

/** What stays in view under a field: its consequence line, then why it is greyed or preset. */
const notesOf = (field: FormField) => fieldNotes(field.consequence, field.notice);

/** Form path of a field name; an escaped dot ("node\\.data-dir") stays inside its segment. */
const toNameParts = (name: string): string[] =>
  name.replace(/\\\./g, '__DOT__').split('.').map((p: string) => p.replace(/__DOT__/g, '.'));

/**
 * Whether a field's `requiredWhenContext` makes it mandatory: the selected context is not the managed one, resolves
 * the named field to the given value, and does not resolve `unlessContext` to 'true'.
 */
export function requiredByContextOf(
  rule: { field: string; equals: string; unlessContext?: string } | undefined,
  resolved: { value?: string; kind?: string; resolved: boolean },
  unless: { value?: string; resolved: boolean },
): boolean {
  if (!rule || !resolved.resolved || !resolved.kind || resolved.kind === 'MANAGED') return false;
  if (String(resolved.value).toLowerCase() !== String(rule.equals).toLowerCase()) return false;
  return !(rule.unlessContext && unless.resolved && String(unless.value).toLowerCase() === 'true');
}

/** Whether a group holds, at any depth, a field its `requiredWhenContext` makes mandatory on the selected context. */
export function groupHoldsRequiredByContext(
  fields: any[] | undefined,
  context: { resolvedFields?: Record<string, any>; kind?: string } | null | undefined,
): boolean {
  const resolvedOf = (key?: string) => {
    const value = key ? context?.resolvedFields?.[key] : undefined;
    return { value, kind: context?.kind, resolved: value != null && value !== '' };
  };
  return (fields || []).some((f: any) => !!f && (
    requiredByContextOf(f.requiredWhenContext, resolvedOf(f.requiredWhenContext?.field),
      resolvedOf(f.requiredWhenContext?.unlessContext))
    || groupHoldsRequiredByContext(f.fields, context)));
}

const DynamicFormField: React.FC<{ field: FormField; upgradeMode?: boolean }> = ({ field, upgradeMode }) => {
  const form = Form.useFormInstance();
  // antd setFieldValue/setFieldsValue do NOT fire the Form's onValuesChange, so any programmatic
  // set below must call this to push the value into the wizard's installValues. See fieldSync.ts.
  const syncFields = React.useContext(FieldSyncContext);
  // `requiredWhenContext`: mandatory once a non-managed Platform Context resolves the named
  // capability field to the given value (hook called unconditionally — rule-of-hooks).
  // `unlessContext`: a field of the context that lifts the requirement once the context resolves it to 'true', e.g.
  // the KDC account KDPS issues the keytab with, which makes a keytab made elsewhere optional.
  const reqWhen = (field as any).requiredWhenContext as { field: string; equals: string; unlessContext?: string } | undefined;
  const reqCtx = useResolvedContextValue(reqWhen?.field);
  const unlessCtx = useResolvedContextValue(reqWhen?.unlessContext);
  const requiredByContext = requiredByContextOf(reqWhen, reqCtx, unlessCtx);
  const contextInfo = React.useContext(ResolvedContextValuesContext);
  const rules = [{
    required: (field as any).required || requiredByContext,
    message: requiredByContext
      ? (reqWhen?.unlessContext === 'kerberos.kdcAccount'
        // Why KDPS cannot issue it, and the two ways out.
        ? `'${field.label}' is required: the selected Platform Context uses Kerberos and holds no KDC account, so KDPS`
          + ' cannot issue the keytab itself. Give the context a KDC account (Platform Contexts), or name a Secret'
          + ' holding the keytab here.'
        : `'${field.label}' is required: the selected Platform Context resolves ${reqWhen?.field} to '${reqCtx.value}'.`)
      : `Field '${field.label}' is required.`,
  }, ...patternRules(field.pattern, field.validationHint)];
  const isLocked = upgradeMode && (field.name === 'releaseName' || field.name === 'namespace');
  const disabledProp = (field as any).disabled || isLocked;
  const nameParts = toNameParts(field.name);
  // Cluster capabilities (cert-manager / external-secrets / OpenShift) drive the
  // adaptive filtering of select options below. We call the hook unconditionally
  // so React's rule-of-hooks holds regardless of field type.
  const caps = useCapabilities();
  // Upgrade/Config of a deployed release: select options marked `upgradeOnly` (e.g. "Keep current certificate")
  // only make sense there.
  const upgrading = React.useContext(UpgradeModeContext);
  // When this field is a `requiresContext.when` trigger (e.g. atlasFederation.enabled), wrap it
  // in a subtle accent so the operator sees it depends on the selected Platform Context.
  const linked = useIsContextLinked(field.name);
  // For a `context-resolved` field: the value KDPS derives for this field's `contextField`
  // (e.g. "hive.hs2HostPort") on the selected Platform Context, plus a local toggle that
  // lets the operator opt into overriding it. Hooks run unconditionally (rule-of-hooks).
  const ctxResolved = useResolvedContextValue((field as any).contextField);
  const [overrideOn, setOverrideOn] = React.useState(false);
  const wrapLinked = (node: React.ReactNode): React.ReactNode => linked ? (
    <div style={{ borderLeft: '3px solid var(--linked)', background: 'rgba(var(--linked-rgb), 0.10)', borderRadius: 4, padding: '8px 12px', marginBottom: 16 }}>
      {node}
    </div>
  ) : node;
  const capabilityAvailable = (cap?: string): boolean => fieldCapabilityAvailable(cap, caps);

  const condition = (field as any).condition;
  // Always call useWatch in the same order; pass undefined when no condition.
  const watchedValue = Form.useWatch(condition ? condition.field.split('.') : undefined, form);
  // condition.value may be a scalar (legacy) or an array of allowed values
  // (e.g. `"value": ["signedByAmbariCA", "signedByCompanyCA"]` — show this
  // field when the watched value matches ANY entry). Without the array branch,
  // such fields would never render because `array === scalar` is always false.
  //
  // condition.operator: optional, defaults to equality. "non-empty" lets a field
  // gate-show only when another field has a non-blank string value — useful for
  // external-auth-target groups that should only appear when the corresponding
  // URL override has been filled in.
  //
  // The deploy-time check of `requiredUnlessAny` uses the same test (conditionMet), so both skip the same fields.
  const isVisible = conditionMet(condition, watchedValue);
  if (!isVisible) return null;
  // Field-level capability gate (mirrors the option-level `capability` on selects):
  // hide the whole field when its required cluster capability/platform is absent —
  // e.g. a field with `"capability": "openshift"` only renders on OpenShift clusters.
  if (!capabilityAvailable((field as any).capability)) return null;

  switch (field.type) {
    case 'group': {
      // Groups marked `collapsed: true` render as an antd Collapse panel (closed by default)
      // instead of a Card. Used for "Advanced — usually leave blank" sections like
      // `ingressTuning` so they don't clutter the wizard but stay accessible.
      const isCollapsible = Boolean((field as any).collapsed);
      // A field of the group the selected context makes mandatory (a keytab KDPS cannot issue) must be seen: the
      // group then starts open.
      const holdsRequired = isCollapsible && groupHoldsRequiredByContext((field as any).fields, contextInfo);
      const children = (field as any).fields.map((subField: FormField) => (
        <DynamicFormField key={subField.name} field={subField} />
      ));
      if (isCollapsible) {
        return (
          <Collapse
            size="small"
            style={{ marginBottom: 16 }}
            key={holdsRequired ? `${field.name}-open` : field.name}
            defaultActiveKey={holdsRequired ? [field.name] : undefined}
            items={[{
              key: field.name,
              label: (
                <span>
                  {field.label}
                  <MoreHelpIcon field={field as any} />
                </span>
              ),
              children,
            }]}
          />
        );
      }
      return (
        <Card title={<>{field.label}<MoreHelpIcon field={field as any} /></>} size="small" style={{ marginBottom: 16 }}>
          {children}
        </Card>
      );
    }
    case 'external-auth-target':
      return <ExternalAuthTargetField field={field as ExternalAuthTargetFormField} />;
    case 'service-select':
    case 'hadoop-discovery': {
      const f = field as any;
      if (f.targetHost || f.targetPort || f.targetFields) {
        return (
          <ServiceSelect
            field={f}
            onValueSelect={(svcOrVal) => {
              const host = typeof svcOrVal === 'object' ? svcOrVal?.value : svcOrVal;
              const port = typeof svcOrVal === 'object' ? pickServicePort(svcOrVal as any, f.preferPortName) : undefined;
              if (f.targetHost && host != null) form.setFieldValue(f.targetHost.split('.'), host);
              if (f.targetPort && port != null) form.setFieldValue(f.targetPort.split('.'), Number(port));
              // `targetFields`: other fields filled from the picked Service, e.g. a URL built from its host and port
              // (see discoveredFieldValue).
              if (f.targetFields && host != null) {
                for (const [target, template] of Object.entries(f.targetFields as Record<string, string>)) {
                  const value = discoveredFieldValue(template, String(host), port);
                  if (value != null) form.setFieldValue(target.split('.'), value);
                }
              }
              syncFields?.();
            }}
          />
        );
      }
      return <ServiceSelect field={f} rules={rules} />;
    }
    case 'monitoring-discovery':
      return (
        <ServiceSelect
          field={field as any}
          onValueSelect={(val, auto) => {
            const parsed = parseDiscoveryChoice(val);
            const current = form.getFieldValue('monitoring') || {};
            // An automatic choice never replaces an address the operator already set.
            if (auto && current.url) return false;
            if (parsed?.namespace || parsed?.release) {
              form.setFieldsValue({ monitoring: monitoringFieldsFromDiscovery(parsed, current) });
              syncFields?.();
              // e.g. a Prometheus that only reads ServiceMonitors from its own namespace
              if (parsed.warning) message.warning(parsed.warning, 8);
            }
          }}
        />
      );
    case 'keda-discovery':
      return (
        <ServiceSelect
          field={field as any}
          onValueSelect={(val) => {
            const parsed = parseDiscoveryChoice(val);
            // Auto-fill the KEDA namespace (and release when Helm-installed) from the detected operator
            // so a reused install is honoured and the skip check looks in the right place.
            if (parsed?.namespace || parsed?.release) {
              form.setFieldsValue({
                keda: {
                  ...(form.getFieldValue('keda') || {}),
                  ...(parsed.namespace ? { namespace: parsed.namespace } : {}),
                },
              });
              syncFields?.();
            }
          }}
        />
      );
    case 'openshift-monitoring-notice':
      return <OpenShiftMonitoringNotice />;
    case 'context-resolved': {
      const f = field as any;
      // No value resolved from the context. For a MANAGED context this means the capability
      // isn't present; for an EXTERNAL context (no backing Ambari) the operator supplies it
      // directly and the KDPS engine computes the connection (e.g. scheme) from raw props.
      if (!ctxResolved.resolved) {
        // EXTERNAL context + `externalFields` declared: render the raw HiveServer2 properties
        // (transport / TLS) the operator sets, and the KDPS engine derives the scheme from them —
        // the operator never hand-types 'hive+https'. The scheme field's own value stays blank so
        // the backend computes it (computeHiveSchemeFromTransport).
        const ext = f.externalFields as any[] | undefined;
        if (ctxResolved.kind === 'EXTERNAL' && Array.isArray(ext) && ext.length) {
          return wrapLinked(
            <div style={{ borderLeft: '3px solid #d46b08', background: 'rgba(212,107,8,0.04)', borderRadius: 4, padding: '8px 12px', marginBottom: 16 }}>
              <Typography.Text strong>{field.label}</Typography.Text><MoreHelpIcon field={field as any} />{' '}
              <Typography.Text type="secondary" style={{ fontSize: 12 }}>
                — external context: KDPS computes this from the properties below
              </Typography.Text>
              <div style={{ marginTop: 8 }}>
                {ext.map((sf: any) => <DynamicFormField key={sf.name} field={sf} />)}
              </div>
            </div>
          );
        }
        return wrapLinked(
          <Form.Item name={nameParts} label={field.label} tooltip={moreHelpTooltip(field as any)} rules={rules}
            extra={fieldNotes(ctxResolved.kind === 'EXTERNAL'
              ? 'External context — provide this value; KDPS computes the connection from it.'
              : undefined, f.consequence, f.notice)}>
            <Input placeholder={f.placeholder} disabled={disabledProp} />
          </Form.Item>
        );
      }
      // MANAGED / resolved → render the KDPS-derived value read-only in "blue" with an
      // Override switch. Left off, the override stays blank and the engine uses the context
      // value (host:port / scheme / auth are all delivered by KDPS, not typed by the operator).
      return wrapLinked(
        <Form.Item label={field.label} tooltip={moreHelpTooltip(field as any)} extra={notesOf(f)} style={{ marginBottom: 16 }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
            <Tag color="blue" style={{ fontSize: 13, padding: '2px 10px', margin: 0 }}>
              <ApiOutlined /> {ctxResolved.value}
            </Tag>
            <Typography.Text type="secondary" style={{ fontSize: 12 }}>computed by KDPS</Typography.Text>
            <span style={{ flex: 1 }} />
            <Switch size="small" checked={overrideOn}
              onChange={(on) => { setOverrideOn(on); if (!on) form.setFieldValue(nameParts, undefined); }} />
            <Typography.Text style={{ fontSize: 12 }}>Override</Typography.Text>
          </div>
          <Form.Item name={nameParts} noStyle hidden={!overrideOn}>
            <Input style={{ marginTop: 8 }} placeholder={ctxResolved.value} disabled={!overrideOn} />
          </Form.Item>
        </Form.Item>
      );
    }
    case 'k8s-discovery':
    case 'secret-discovery':
    case 'cluster-issuer-discovery':
    case 'secret-store-discovery': {
      const f = field as any;
      if (f.targetHost || f.targetPort || f.targetFields) {
        return (
          <ServiceSelect
            field={f}
            onValueSelect={(svcOrVal) => {
              const host = typeof svcOrVal === 'object' ? svcOrVal?.value : svcOrVal;
              const port = typeof svcOrVal === 'object' ? pickServicePort(svcOrVal as any, f.preferPortName) : undefined;
              if (f.targetHost && host != null) form.setFieldValue(f.targetHost.split('.'), host);
              if (f.targetPort && port != null) form.setFieldValue(f.targetPort.split('.'), Number(port));
              // `targetFields`: other fields filled from the picked Service, e.g. a URL built from its host and port
              // (see discoveredFieldValue).
              if (f.targetFields && host != null) {
                for (const [target, template] of Object.entries(f.targetFields as Record<string, string>)) {
                  const value = discoveredFieldValue(template, String(host), port);
                  if (value != null) form.setFieldValue(target.split('.'), value);
                }
              }
              syncFields?.();
            }}
          />
        );
      }
      return <ServiceSelect field={f} rules={rules} />;
    }
    case 'select':
      return (
        <Form.Item name={nameParts} label={field.label} tooltip={moreHelpTooltip(field as any)} rules={rules} extra={notesOf(field)}>
          <Select disabled={disabledProp}>
            {(field as any).options
              // Options can declare `capability: "certManager" | "externalSecrets"` so the
              // wizard hides modes whose backing operator isn't installed. Until the
              // capabilities probe returns we render everything (fail-open) so the form
              // doesn't briefly appear empty on first paint.
              .filter((opt: any) => capabilityAvailable(opt.capability) && (upgrading || !opt.upgradeOnly))
              .map((opt: any) => (
                <Option key={opt.value} value={opt.value}>
                  {opt.label}
                </Option>
              ))}
          </Select>
        </Form.Item>
      );
    case 'number':
      return (
        <Form.Item name={nameParts} label={field.label} tooltip={moreHelpTooltip(field as any)} rules={rules} extra={notesOf(field)}>
          <InputNumber style={{ width: '100%' }} disabled={disabledProp}
            min={(field as any).min} max={(field as any).max} />
        </Form.Item>
      );
    case 'boolean':
      // An error the step's Next found (e.g. a Hive write option the context's warehouse cannot take) shows the field red;
      // a warning (e.g. no warehouse location to give a right on) shows it in the warning colour, an error winning.
      return wrapLinked(
        <Form.Item name={nameParts} valuePropName="checked" style={{ marginBottom: 8 }}
          validateStatus={(field as any).error ? 'error' : (field as any).warning ? 'warning' : undefined}
          help={(field as any).error ?? (field as any).warning} extra={notesOf(field)}>
          <Checkbox disabled={disabledProp}>{field.label}<MoreHelpIcon field={field as any} /></Checkbox>
        </Form.Item>
      );
    case 'trino-catalog-select':
      // Reusable Trino catalogs (ids). The backend snapshots the selected catalogs' properties into
      // the release values at deploy time, so the value never carries the properties themselves.
      return (
        <Form.Item name={nameParts} label={field.label} tooltip={moreHelpTooltip(field as any)} rules={rules} extra={notesOf(field)}>
          <TrinoCatalogSelect disabled={disabledProp} />
        </Form.Item>
      );
    // A pasted file (a PEM certificate and its key): a single-line input would drop its line breaks, and a PEM block
    // without them cannot be read.
    case 'content':
    case 'textarea':
      // Multi-line free text. Used where the operator supplies a block the backend parses rather
      // than a single scalar (e.g. extra Trino catalogs as plain .properties sections), so the
      // content is deliberately NOT interpreted here.
      return (
        <Form.Item name={nameParts} label={field.label} tooltip={moreHelpTooltip(field as any)} rules={rules} extra={notesOf(field)}>
          <Input.TextArea
            disabled={disabledProp}
            rows={(field as any).rows || 10}
            spellCheck={false}
            placeholder={(field as any).placeholder}
            style={{ fontFamily: 'var(--mono)' }}
          />
        </Form.Item>
      );
    case 'string':
    default: {
      // `resourceCheck`: compare the value with the limit in another field (e.g. a Java heap against the pod memory
      // limit), re-checked whenever that limit changes. Its error, like a `pattern`'s `validationHint`, shows under
      // the input; the field's help stays behind the ⓘ.
      const check = field.resourceCheck;
      const limitParts = check?.limitField ? toNameParts(check.limitField) : undefined;
      const checkRules: Rule[] = check && limitParts ? [{
        validator: (_rule: unknown, value: unknown) => {
          const error = resourceCheckError(check, value, form.getFieldValue(limitParts));
          return error ? Promise.reject(new Error(error)) : Promise.resolve();
        },
      }] : [];
      // `requiredUnlessAny`: mandatory while the other fields it names are all empty, re-checked when they change.
      const unless = field.requiredUnlessAny;
      const unlessParts = Array.isArray(unless?.fields) ? unless!.fields.map(toNameParts) : [];
      if (unless && unlessParts.length) {
        checkRules.push({
          validator: (_rule: unknown, value: unknown) => {
            const error = requiredUnlessAnyError(unless, value, unlessParts.map(p => form.getFieldValue(p)), field.label);
            return error ? Promise.reject(new Error(error)) : Promise.resolve();
          },
        });
      }
      const dependencies = [...(limitParts ? [limitParts] : []), ...unlessParts];
      return (
        <Form.Item name={nameParts} label={field.label} tooltip={moreHelpTooltip(field as any)} rules={[...rules, ...checkRules]}
          extra={notesOf(field)} dependencies={dependencies.length ? dependencies : undefined}>
          <Input
            disabled={disabledProp}
            placeholder={field.placeholder}
            onChange={(e) => {
              // For Hive override, also populate the base metastore field so bindings pick it up.
              if (field.name === 'ui_hive_metastore_uri_override') {
                form.setFieldsValue({ ui_hive_metastore_uri: e.target.value });
              }
            }}
          />
        </Form.Item>
      );
    }
  }
};

export default DynamicFormField;
