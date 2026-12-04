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

import React, { useEffect, useState } from "react";
import type { ColumnsType } from "antd/es/table";
import {
  Form, Input, Select, Button, Table, Space, Popconfirm,
  Tooltip, message, Alert, Tag, Modal, Typography, Descriptions, Switch, Collapse, Divider,
} from "antd";
import {
  DeleteOutlined, EditOutlined, PlusOutlined, ReloadOutlined, ApiOutlined,
  DatabaseOutlined, SafetyCertificateOutlined, KeyOutlined, LockOutlined,
  CloudServerOutlined, CheckCircleFilled, CloseCircleFilled, MinusCircleOutlined,
} from "@ant-design/icons";
import {
  getContexts, saveContext, deleteContext, getResolvedContext, getContextSchema,
  probeRemoteContext, probeCdpContext, preflightContext, testContextKdcAccount, type PreflightResult,
  type PlatformContext, type ResolvedContext, type ContextCapabilitySchema,
  type RemoteProbeResult,
} from "../api/client";
import { storageKey, storedValue } from "../utils/contextFieldKeys";
import {
  SECTIONS, sectionOf, tierOf, discovers, kdcFieldShown, principalWithRealm, principalWithoutRealm,
  discoveredValues, type SectionKey,
} from "../utils/contextSections";
import "./Page.css";

const { Title, Text, Paragraph } = Typography;

/** The kerberos capability's group of KDC account fields (kerberos.json), where its Test button goes. */
const KDC_ACCOUNT_GROUP = "KDC account (release principals)";

const filledValue = (value: unknown): boolean => value !== undefined && value !== null && value !== "";

export default function ContextsPage() {
  const [contexts, setContexts] = useState<PlatformContext[]>([]);
  const [loading, setLoading] = useState(false);
  const [saving, setSaving] = useState(false);
  const [modalOpen, setModalOpen] = useState(false);
  const [editing, setEditing] = useState<PlatformContext | null>(null);
  const [resolved, setResolved] = useState<Record<string, ResolvedContext>>({});
  const [detail, setDetail] = useState<{ ctx: PlatformContext; r?: ResolvedContext } | null>(null);
  const [schema, setSchema] = useState<ContextCapabilitySchema[]>([]);
  const [form] = Form.useForm();
  // Drives the add/edit form: EXTERNAL shows the per-capability fields; REMOTE shows the
  // "connect to a remote cluster's Ambari" fields.
  const watchedKind = Form.useWatch("kind", form);
  // REMOTE "test connection & list clusters": result populates the cluster picker + shows the
  // remote Ambari version. Reset whenever the modal (re)opens.
  const [probing, setProbing] = useState(false);
  const [probeResult, setProbeResult] = useState<RemoteProbeResult | null>(null);
  // The test of the KDC account saved with the context being edited.
  const [kdcTest, setKdcTest] = useState<{ loading?: boolean; ok?: boolean; text?: string } | null>(null);
  const [preflightLoadingId, setPreflightLoadingId] = useState<string | null>(null);
  const [preflight, setPreflight] = useState<PreflightResult | null>(null);
  // The edit dialog shows one section at a time; every section stays mounted so its values are submitted.
  const [activeSection, setActiveSection] = useState<SectionKey>("connection");
  // Sections holding a field the last submit refused.
  const [sectionErrors, setSectionErrors] = useState<SectionKey[]>([]);
  // The check of the saved Ranger / Atlas connection run from its own section.
  const [componentCheck, setComponentCheck] =
    useState<Record<string, { loading?: boolean; ok?: boolean; text?: string }>>({});
  const allValues = Form.useWatch([], form) as Record<string, any> | undefined;

  const handlePreflight = async (c: PlatformContext) => {
    setPreflightLoadingId(c.id);
    try {
      const r = await preflightContext(c.id);
      setPreflight(r);
    } catch (err: any) {
      setPreflight({ context: c.name, ok: false, error: err?.message || "Preflight failed" });
    } finally {
      setPreflightLoadingId(null);
    }
  };

  /** Live-test the remote Ambari connection and list its clusters (REMOTE form helper). */
  const doProbe = async () => {
    const v = form.getFieldsValue(["remoteAmbariUrl", "remoteUsername", "remotePassword", "verifySsl"]);
    if (!v.remoteAmbariUrl || !v.remoteUsername || !v.remotePassword) {
      message.warning("Enter the Ambari URL, username and password first.");
      return;
    }
    setProbing(true);
    try {
      const res = await probeRemoteContext({
        remoteAmbariUrl: v.remoteAmbariUrl,
        remoteUsername: v.remoteUsername,
        remotePassword: v.remotePassword,
        verifySsl: v.verifySsl !== false,
      });
      setProbeResult(res);
      if (res.ok) {
        message.success(`Connected — ${res.clusters?.length ?? 0} cluster(s) found.`);
        // Auto-select the single cluster, or keep the current value if it is in the list.
        const list = res.clusters ?? [];
        const cur = form.getFieldValue("clusterName");
        if (list.length === 1) form.setFieldsValue({ clusterName: list[0] });
        else if (cur && !list.includes(cur)) { /* keep typed value */ }
      } else {
        message.error(res.error || "Connection failed.");
      }
    } catch (e: any) {
      setProbeResult({ ok: false, error: e?.message || "Connection failed." });
      message.error(e?.message || "Connection failed.");
    } finally {
      setProbing(false);
    }
  };

  /** Live-test the Cloudera Manager connection and list its clusters (CDP form helper). */
  const doProbeCdp = async () => {
    const v = form.getFieldsValue(["cmUrl", "cmUsername", "cmPassword", "verifySsl"]);
    if (!v.cmUrl || !v.cmUsername || !v.cmPassword) {
      message.warning("Enter the Cloudera Manager URL, username and password first.");
      return;
    }
    setProbing(true);
    try {
      const res = await probeCdpContext({
        cmUrl: v.cmUrl,
        cmUsername: v.cmUsername,
        cmPassword: v.cmPassword,
        verifySsl: v.verifySsl !== false,
      });
      setProbeResult(res);
      if (res.ok) {
        message.success(`Connected — ${res.clusters?.length ?? 0} cluster(s) found.`);
        const list = res.clusters ?? [];
        if (list.length === 1) form.setFieldsValue({ clusterName: list[0] });
      } else {
        message.error(res.error || "Connection failed.");
      }
    } catch (e: any) {
      setProbeResult({ ok: false, error: e?.message || "Connection failed." });
      message.error(e?.message || "Connection failed.");
    } finally {
      setProbing(false);
    }
  };

  useEffect(() => { getContextSchema().then(setSchema).catch(() => setSchema([])); }, []);

  // Form item name for a capability field — "<capability>__<name>", unique on screen. The context config
  // stores the value under storageKey(field) instead.
  const fieldKey = (cap: string, name: string) => `${cap}__${name}`;

  const fetchContexts = async () => {
    setLoading(true);
    try {
      const data = await getContexts();
      setContexts(data);
      // Resolve every context (operational/security view) — best-effort per context.
      const entries = await Promise.all(data.map(async (c) => {
        try { return [c.id, await getResolvedContext(c.id)] as const; }
        catch { return [c.id, undefined] as const; }
      }));
      const map: Record<string, ResolvedContext> = {};
      for (const [id, r] of entries) if (r) map[id] = r;
      setResolved(map);
    } catch (err: any) {
      message.error(`Context loading error: ${err}`);
    } finally {
      setLoading(false);
    }
  };

  useEffect(() => { fetchContexts(); }, []);

  // External-context schema fields: every capability field that isn't managed-only.
  const externalFields = () =>
    schema.flatMap((cap) =>
      (cap.fields || [])
        .filter((f) => f.appliesTo !== "MANAGED")
        .map((f) => ({ cap, f })));

  // A capability field's `appliesTo` is a comma-list of context KINDS it must be entered for by hand.
  // Absent → EXTERNAL only (the historical default); a "MANAGED" entry means the value is resolved live
  // and is never a manual field. This lets a field (e.g. krb5.conf or Keycloak admin creds) apply to
  // BOTH EXTERNAL and CDP — Cloudera Manager cannot discover those, so a CDP context must supply them too.
  const appliesToKind = (appliesTo: string | undefined, kind: string): boolean => {
    if (!appliesTo) return kind === "EXTERNAL";
    const kinds = appliesTo.split(",").map((s) => s.trim().toUpperCase());
    if (kinds.includes("MANAGED")) return false;
    return kinds.includes(kind.toUpperCase());
  };

  // Capability fields a CDP context must supply by hand (Kerberos krb5.conf, OIDC/Keycloak creds) —
  // everything else about a CDP cluster is discovered from Cloudera Manager.
  // Capability fields the operator may set on an auto-discovering context (CDP / REMOTE) — either
  // things the source can't discover (Kerberos krb5.conf, OIDC creds) or overrides of a discovered
  // value (e.g. the Hive metastore service principal). Filtered by the field's appliesTo for the kind.
  const capabilityFieldsForKind = (kind: string) =>
    schema.flatMap((cap) =>
      (cap.fields || [])
        .filter((f) => appliesToKind(f.appliesTo, kind))
        .map((f) => ({ cap, f })));
  const cdpCapabilityFields = () => capabilityFieldsForKind("CDP");

  /** Capability fields the form of this kind offers, in schema order. */
  const kindEntries = (kind: string | undefined) =>
    (kind === "CDP" || kind === "REMOTE" ? capabilityFieldsForKind(kind) : externalFields())
      .map(({ cap, f }) => ({ cap: cap.capability, capLabel: cap.label || cap.capability, f }));

  /** The realm the KDC account is in: the one typed in the form, else the one discovered for the saved context. */
  const contextRealm = (values?: Record<string, any>): string | undefined => {
    const typed = (values ?? allValues)?.[fieldKey("kerberos", "realm")];
    if (typeof typed === "string" && typed.trim()) return typed.trim();
    const found = editing ? resolved[editing.id]?.resolvedFields?.["kerberos.realm"] : undefined;
    return typeof found === "string" && found ? found : undefined;
  };

  /** Form item names of a section's fixed (non-capability) fields, for its status and its errors. */
  const FIXED_FIELDS: Partial<Record<SectionKey, string[]>> = {
    connection: ["id", "name", "description", "kind", "remoteAmbariUrl", "remoteUsername", "remotePassword",
      "cmUrl", "cmUsername", "cmPassword", "clusterName", "verifySsl", "autoConfigureRemote"],
    ranger: ["rangerAdminUsername", "rangerAdminPassword", "rangerHiveService"],
    atlas: ["federationUser", "federationPassword"],
  };

  /** The section a form item belongs to. */
  const sectionOfFormItem = (name: string): SectionKey => {
    for (const [section, names] of Object.entries(FIXED_FIELDS)) {
      if (names!.includes(name)) return section as SectionKey;
    }
    const split = name.indexOf("__");
    return split > 0 ? sectionOf(name.slice(0, split)) : "connection";
  };

  /** One capability field as a form item. A KDC-account field irrelevant to the chosen KDC type is hidden. */
  const renderField = (cap: string, f: any): React.ReactNode => {
    const key = fieldKey(cap, f.name);
    const value = allValues?.[key];
    const realm = contextRealm();
    let input: React.ReactNode;
    let rules: any[] | undefined;
    if (cap === "kerberos" && f.name === "kdcAdminPrincipal") {
      input = <Input placeholder={realm ? "account name" : f.placeholder} addonAfter={realm ? `@${realm}` : undefined} />;
      rules = [{
        validator: (_: unknown, v: string) => (!v || realm || v.includes("@")
          ? Promise.resolve()
          : Promise.reject(new Error("Type the full principal (account@REALM): the realm of this context is not known yet."))),
      }];
    } else if (f.type === "password") {
      input = <Input.Password placeholder={editing && f.secret ? "(unchanged)" : f.placeholder} autoComplete="new-password" />;
    } else if (f.type === "enum") {
      input = <Select options={(f.options || []).map((o: string) => ({ value: o, label: o }))} />;
    } else if (f.type === "boolean") {
      input = <Select options={[{ value: true, label: "true" }, { value: false, label: "false" }]} />;
    } else if (f.type === "textarea") {
      input = <Input.TextArea rows={8} placeholder={f.placeholder} style={{ fontFamily: "var(--mono, monospace)", fontSize: 12 }} />;
    } else {
      input = <Input placeholder={f.placeholder} />;
    }
    if (cap === "kerberos" && f.name === "realm") {
      rules = [{
        warningOnly: true,
        validator: (_: unknown, v: string) => (v && v !== v.toUpperCase()
          ? Promise.reject(new Error("Kerberos realms are normally upper-case, and a KDC looks them up case-sensitively."))
          : Promise.resolve()),
      }];
    }
    const hidden = cap === "kerberos"
      && !kdcFieldShown(f.name, allValues?.[fieldKey("kerberos", "kdcType")], value);
    return (
      <Form.Item key={key} name={key} label={f.label || f.name} tooltip={f.help} hidden={hidden} rules={rules}>
        {input}
      </Form.Item>
    );
  };

  /** The KDC account test, and what the chosen KDC type asks of the Ambari host. */
  const renderKdcAccountTools = (): React.ReactNode => (
    <div style={{ marginBottom: 12 }}>
      {allValues?.[fieldKey("kerberos", "kdcType")] === "ipa" && (
        <Alert type="info" showIcon style={{ marginBottom: 8 }}
          message="FreeIPA is driven with the ipa client installed on the Ambari server host. For a FreeIPA domain that host is not enrolled in, paste that domain's CA certificate below, unless Ambari's truststore already trusts it." />
      )}
      {editing && (
        <Space wrap>
          <Button size="small" icon={<KeyOutlined />} loading={kdcTest?.loading} onClick={async () => {
            setKdcTest({ loading: true });
            try {
              const r = await testContextKdcAccount(editing.id);
              setKdcTest({ ok: r.ok, text: r.ok ? r.message : r.error });
            } catch (e: any) {
              setKdcTest({ ok: false, text: e?.message || "The test could not be run." });
            }
          }}>Test the saved KDC account</Button>
          <Text type="secondary">Tests what is saved: save your changes first.</Text>
        </Space>
      )}
      {kdcTest?.text && (
        <Alert type={kdcTest.ok ? "success" : "error"} showIcon message={kdcTest.text} style={{ marginTop: 8 }} />
      )}
    </div>
  );

  /** Checks the saved context's Ranger or Atlas connection and keeps the answer in that section. */
  const renderComponentCheck = (component: "Ranger" | "Atlas"): React.ReactNode => {
    if (!editing) return null;
    const state = componentCheck[component];
    return (
      <div style={{ marginBottom: 12 }}>
        <Space wrap>
          <Button size="small" icon={<SafetyCertificateOutlined />} loading={state?.loading} onClick={async () => {
            setComponentCheck((c) => ({ ...c, [component]: { loading: true } }));
            try {
              const r = await preflightContext(editing.id);
              const chk = (r.checks || []).find((x: any) => x.component === component);
              setComponentCheck((c) => ({ ...c, [component]: chk
                ? { ok: chk.skipped ? undefined : !!chk.ok, text: chk.message }
                : { ok: false, text: r.error || `No ${component} check was run.` } }));
            } catch (e: any) {
              setComponentCheck((c) => ({ ...c, [component]: { ok: false, text: e?.message || "The check could not be run." } }));
            }
          }}>Check the saved {component} connection</Button>
          <Text type="secondary">Checks what is saved: save your changes first.</Text>
        </Space>
        {state?.text && (
          <Alert type={state.ok === undefined ? "info" : state.ok ? "success" : "error"} showIcon message={state.text}
            style={{ marginTop: 8 }} />
        )}
      </div>
    );
  };

  /**
   * One section of the dialog: what was discovered, the section's own fields, then its overrides and advanced
   * settings folded. Rendered even when another section is shown, so that its values are submitted.
   */
  const renderSection = (key: SectionKey, fixed?: React.ReactNode): React.ReactNode => {
    const entries = kindEntries(watchedKind).filter((e) => sectionOf(e.cap) === key);
    const tier = (e: (typeof entries)[number]) => tierOf(e.cap, e.f.name, watchedKind, e.f.secret);
    const main = entries.filter((e) => tier(e) === "main");
    const overrides = entries.filter((e) => tier(e) === "override");
    const advanced = entries.filter((e) => tier(e) === "advanced");
    const source = watchedKind === "CDP" ? "Cloudera Manager" : "the remote Ambari";
    const found = editing && discovers(watchedKind)
      ? discoveredValues(resolved[editing.id]?.resolvedFields).filter((d) => {
          if (d.section !== key) return false;
          const e = entries.find((x) => x.cap === d.capability && x.f.name === d.name);
          // A value the operator typed is shown in its own field, not as discovered.
          return !e || (tier(e) !== "main" && !filledValue(storedValue(editing.config, watchedKind, e.f)));
        })
      : [];
    const labelOf = (d: (typeof found)[number]) =>
      schema.find((c) => c.capability === d.capability)?.fields?.find((f) => f.name === d.name)?.label || d.name;
    const setCount = (list: typeof entries) =>
      list.filter((e) => filledValue(allValues?.[fieldKey(e.cap, e.f.name)])).length;
    const folds = [
      overrides.length > 0 && {
        key: "overrides", forceRender: true,
        label: `Override discovered values${setCount(overrides) ? ` (${setCount(overrides)} set)` : ""}`,
        children: (
          <>
            <Paragraph type="secondary" style={{ fontSize: 12 }}>
              Leave blank to use what {source} reports.
            </Paragraph>
            {overrides.map((e) => renderField(e.cap, e.f))}
          </>
        ),
      },
      advanced.length > 0 && {
        key: "advanced", forceRender: true,
        label: `Advanced${setCount(advanced) ? ` (${setCount(advanced)} set)` : ""}`,
        children: <>{advanced.map((e) => renderField(e.cap, e.f))}</>,
      },
    ].filter(Boolean) as any[];
    let lastGroup: string | undefined;
    return (
      <div key={key} data-section={key} style={{ display: activeSection === key ? "block" : "none" }}>
        {found.length > 0 && (
          <Descriptions size="small" column={1} bordered style={{ marginBottom: 16 }}
            title={<Text type="secondary" style={{ fontSize: 12, fontWeight: 400 }}>From {source}</Text>}>
            {found.map((d) => (
              <Descriptions.Item key={`${d.capability}.${d.name}`} label={labelOf(d)}>
                <Text style={{ wordBreak: "break-all" }}>{d.value}</Text>
              </Descriptions.Item>
            ))}
          </Descriptions>
        )}
        {fixed}
        {main.map((e, index) => {
          const group = e.f.group || e.capLabel;
          const heading = index > 0 && group !== lastGroup;
          const kdcStart = group === KDC_ACCOUNT_GROUP && group !== lastGroup;
          lastGroup = group;
          return (
            <React.Fragment key={fieldKey(e.cap, e.f.name)}>
              {heading && <Divider orientation="left" orientationMargin={0} plain>{group}</Divider>}
              {kdcStart && renderKdcAccountTools()}
              {renderField(e.cap, e.f)}
            </React.Fragment>
          );
        })}
        {key === "ranger" && renderComponentCheck("Ranger")}
        {key === "atlas" && renderComponentCheck("Atlas")}
        {folds.length > 0 && <Collapse ghost size="small" items={folds} style={{ marginTop: 4 }} />}
      </div>
    );
  };

  /** The sections this kind of context has something in. */
  const sectionsForKind = (): Array<{ key: SectionKey; label: string }> => {
    const used = new Set<SectionKey>(kindEntries(watchedKind).map((e) => sectionOf(e.cap)));
    used.add("connection");
    if (watchedKind === "CDP") { used.add("ranger"); used.add("atlas"); }
    return SECTIONS.filter((section) => used.has(section.key));
  };

  /** How many of a section's fields hold a value, counting what was discovered for it. */
  const sectionFilled = (key: SectionKey): number => {
    const typed = Object.entries(allValues || {})
      .filter(([name, value]) => name !== "kind" && name !== "verifySsl" && name !== "autoConfigureRemote"
        && sectionOfFormItem(name) === key && filledValue(value)).length;
    const found = editing && discovers(watchedKind)
      ? discoveredValues(resolved[editing.id]?.resolvedFields).filter((d) => d.section === key).length : 0;
    return typed + found;
  };

  const openAdd = () => {
    setEditing(null);
    setProbeResult(null);
    setKdcTest(null);
    setActiveSection("connection"); setSectionErrors([]); setComponentCheck({});
    form.resetFields();
    const init: any = { kind: "EXTERNAL", verifySsl: true };
    externalFields().forEach(({ cap, f }) => {
      if (!f.secret && f.default !== undefined) init[fieldKey(cap.capability, f.name)] = f.default;
    });
    form.setFieldsValue(init);
    setModalOpen(true);
  };

  const openEdit = (ctx: PlatformContext) => {
    setEditing(ctx);
    setProbeResult(null);
    setKdcTest(null);
    setActiveSection("connection"); setSectionErrors([]); setComponentCheck({});
    form.resetFields();
    const vals: any = { id: ctx.id, name: ctx.name, kind: ctx.kind,
      clusterName: ctx.clusterName, description: ctx.description };
    if (ctx.kind === "REMOTE") {
      vals.remoteAmbariUrl = ctx.config?.remoteAmbariUrl;
      vals.remoteUsername = ctx.config?.remoteUsername;
      vals.verifySsl = ctx.config?.verifySsl !== false; // default true
      // Optional capability overrides (e.g. hive service principal) stored on the context.
      capabilityFieldsForKind("REMOTE").forEach(({ cap, f }) => {
        if (!f.secret) vals[fieldKey(cap.capability, f.name)] = storedValue(ctx.config, "REMOTE", f) ?? f.default;
      });
      // password intentionally not prefilled — write-only, shown as "(unchanged)"
    } else if (ctx.kind === "CDP") {
      vals.cmUrl = ctx.config?.cmUrl;
      vals.cmUsername = ctx.config?.cmUsername;
      vals.verifySsl = ctx.config?.verifySsl !== false; // default true
      vals.rangerAdminUsername = ctx.config?.rangerAdminUsername;
      vals.rangerHiveService = ctx.config?.rangerHiveService;
      vals.federationUser = ctx.config?.federationUser;
      vals.autoConfigureRemote = ctx.config?.autoConfigureRemote !== false; // default true
      // Manual capability fields (Kerberos/OIDC) stored on the CDP context — prefill the non-secret ones.
      cdpCapabilityFields().forEach(({ cap, f }) => {
        if (!f.secret) vals[fieldKey(cap.capability, f.name)] = storedValue(ctx.config, "CDP", f) ?? f.default;
      });
      // cm/ranger/atlas passwords + capability secrets not prefilled — write-only, shown as "(unchanged)"
    } else {
      vals.verifySsl = ctx.config?.verifySsl !== false; // default true
      externalFields().forEach(({ cap, f }) => {
        if (!f.secret) vals[fieldKey(cap.capability, f.name)] = storedValue(ctx.config, "EXTERNAL", f) ?? f.default;
      });
    }
    // The KDC account is shown without the context's realm, which the field displays after it.
    const accountKey = fieldKey("kerberos", "kdcAdminPrincipal");
    const realm = vals[fieldKey("kerberos", "realm")] || resolved[ctx.id]?.resolvedFields?.["kerberos.realm"];
    vals[accountKey] = principalWithoutRealm(vals[accountKey], typeof realm === "string" ? realm : undefined);
    form.setFieldsValue(vals);
    setModalOpen(true);
  };

  const onFinish = async (submitted: any) => {
    setSaving(true);
    setSectionErrors([]);
    try {
      // The KDC account is saved as a full principal, in the context's realm unless another one was typed.
      const accountKey = fieldKey("kerberos", "kdcAdminPrincipal");
      const values = { ...submitted, [accountKey]: principalWithRealm(submitted[accountKey], contextRealm(submitted)) };
      let payload: PlatformContext;
      if (values.kind === "REMOTE") {
        // "Connect to a remote cluster": KDPS discovers the remote cluster's services from its
        // Ambari. The password is write-only — sent only when typed (no clobber on edit) and
        // stored encrypted server-side.
        payload = {
          id: values.id, name: values.name, kind: "REMOTE",
          clusterName: values.clusterName, description: values.description,
          config: {
            remoteAmbariUrl: values.remoteAmbariUrl,
            remoteUsername: values.remoteUsername,
            verifySsl: values.verifySsl !== false, // default true; false = ignore self-signed cert
          },
          secrets: {},
        };
        if (values.remotePassword) payload.secrets!.remotePassword = values.remotePassword;
        // Persist optional capability overrides (e.g. hive service principal) entered on the REMOTE form.
        capabilityFieldsForKind("REMOTE").forEach(({ cap, f }) => {
          const v = values[fieldKey(cap.capability, f.name)];
          if (v === undefined || v === null || v === "") return;
          if (f.secret) payload.secrets![storageKey(f)] = v;
          else payload.config![storageKey(f)] = v;
        });
      } else if (values.kind === "CDP") {
        // CDP / Cloudera Manager: KDPS discovers Hive/Ranger/Atlas from CM. CM connection creds +
        // (CM-opaque) Ranger/Atlas admin creds are stored; passwords are write-only.
        payload = {
          id: values.id, name: values.name, kind: "CDP",
          clusterName: values.clusterName, description: values.description,
          config: {
            cmUrl: values.cmUrl,
            cmUsername: values.cmUsername,
            clusterName: values.clusterName,
            verifySsl: values.verifySsl !== false, // default true; false = accept any certificate
            autoConfigureRemote: values.autoConfigureRemote !== false, // default true
          },
          secrets: {},
        };
        if (values.rangerAdminUsername) payload.config!.rangerAdminUsername = values.rangerAdminUsername;
        if (values.rangerHiveService) payload.config!.rangerHiveService = values.rangerHiveService;
        if (values.federationUser) payload.config!.federationUser = values.federationUser;
        if (values.cmPassword) payload.secrets!.cmPassword = values.cmPassword;
        if (values.rangerAdminPassword) payload.secrets!.rangerAdminPassword = values.rangerAdminPassword;
        if (values.federationPassword) payload.secrets!.federationPassword = values.federationPassword;
        // Manual capability fields CM can't discover (Kerberos krb5.conf, OIDC/Keycloak creds): persist
        // them into config/secrets exactly like an EXTERNAL context so deploys can resolve them.
        cdpCapabilityFields().forEach(({ cap, f }) => {
          const v = values[fieldKey(cap.capability, f.name)];
          if (v === undefined || v === null || v === "") return;
          if (f.secret) payload.secrets![storageKey(f)] = v;   // only sent when typed → no clobber on edit
          else payload.config![storageKey(f)] = v;
        });
      } else {
        payload = {
          id: values.id, name: values.name, kind: "EXTERNAL",
          clusterName: values.clusterName, description: values.description,
          // default true; false = accept any certificate from this context's Ranger and Atlas
          config: { verifySsl: values.verifySsl !== false }, secrets: {},
        };
        externalFields().forEach(({ cap, f }) => {
          const v = values[fieldKey(cap.capability, f.name)];
          if (v === undefined || v === null || v === "") return;
          if (f.secret) payload.secrets![storageKey(f)] = v;     // only sent when typed → no clobber on edit
          else payload.config![storageKey(f)] = v;
        });
      }
      await saveContext(payload);
      message.success(editing ? "Context updated" : "Context created");
      setModalOpen(false);
      fetchContexts();
    } catch (err: any) {
      message.error(`Save error: ${err}`);
    } finally {
      setSaving(false);
    }
  };

  const handleDelete = async (id: string) => {
    try {
      await deleteContext(id);
      message.success("Context deleted");
      fetchContexts();
    } catch (err: any) {
      message.error(`Delete error: ${err}`);
    }
  };

  const columns: ColumnsType<PlatformContext> = [
    { title: "Name", dataIndex: "name", key: "name", render: (n: string, c) => (
        <Space direction="vertical" size={0}>
          <Text strong>{n}</Text>
          {c.clusterName && <Text type="secondary" style={{ fontSize: 12 }}>{c.clusterName}</Text>}
          {(resolved[c.id]?.notices?.length ?? 0) > 0 && (
            <Tooltip title={resolved[c.id]!.notices!.join(" ")}>
              <Tag color="warning" style={{ marginTop: 4 }}>Settings to review</Tag>
            </Tooltip>
          )}
        </Space>
      ) },
    {
      title: "Type", dataIndex: "kind", key: "kind", width: 110,
      render: (k: string) => k === "MANAGED" ? <Tag color="blue">Managed</Tag>
        : k === "REMOTE" ? <Tag color="geekblue">Remote Ambari</Tag>
        : k === "CDP" ? <Tag color="gold">Cloudera CDP</Tag>
        : <Tag color="purple">External</Tag>,
    },
    {
      title: "Components", key: "components",
      render: (_: any, c: PlatformContext) => {
        const r = resolved[c.id];
        if (!r) return <Text type="secondary">resolving…</Text>;
        const tags = [];
        if (r.atlasManaged || r.atlasUrl) tags.push(<Tag key="a" icon={<DatabaseOutlined />} color="cyan">Atlas</Tag>);
        if (r.rangerManaged || r.rangerUrl) tags.push(<Tag key="r" icon={<SafetyCertificateOutlined />} color="volcano">Ranger</Tag>);
        if (r.kerberosRealm) tags.push(<Tag key="k" icon={<KeyOutlined />} color="geekblue">Kerberos</Tag>);
        return tags.length ? <Space size={4} wrap>{tags}</Space> : <Text type="secondary">—</Text>;
      },
    },
    {
      // The platform's security posture — NOT Atlas's own login mode. A cluster can run
      // Kerberos + OIDC + Ranger while Atlas's internal auth is "basic"; surfacing only
      // atlasAuthMode here read as "the context is insecure", which it isn't. We show the
      // real platform auth/authorization and relegate Atlas's own mode to a labelled detail.
      title: "Security", key: "security",
      render: (_: any, c: PlatformContext) => {
        const r = resolved[c.id];
        if (!r) return <Text type="secondary">resolving…</Text>;
        const oidc = r.resolvedFields?.["oidc.issuerUrl"];
        const ranger = r.rangerManaged || !!r.rangerUrl || r.atlasAclMode === "ranger";
        const tags = [];
        if (r.kerberosRealm) tags.push(<Tag key="k" color="geekblue"><KeyOutlined /> Kerberos · {r.kerberosRealm}</Tag>);
        if (oidc) tags.push(<Tag key="o" color="green">OIDC SSO</Tag>);
        if (ranger) tags.push(<Tag key="r" color="volcano">Ranger authz</Tag>);
        if (!r.kerberosRealm && !oidc) tags.push(<Tag key="n" color="default">no platform auth</Tag>);
        if (r.atlasManaged && r.atlasAuthMode) {
          tags.push(<Tag key="aa" color="default" style={{ opacity: 0.75 }}>Atlas login: {r.atlasAuthMode}</Tag>);
        }
        return <Space size={4} wrap>{tags}</Space>;
      },
    },
    {
      title: "Actions", key: "actions", fixed: "right", width: 150,
      render: (_: any, c: PlatformContext) => {
        // MANAGED is virtual: connection + security are resolved live from Ambari and ops are
        // delegated to the Ambari server, so there is nothing to edit here (edit the cluster in
        // Ambari). Show that explicitly rather than an empty cell that looks broken.
        if (c.kind === "MANAGED") {
          return (
            <Tooltip title="Managed by Ambari — connection and security are resolved live; manage the cluster in Ambari.">
              <Tag icon={<LockOutlined />} color="default">Ambari-managed</Tag>
            </Tooltip>
          );
        }
        // EXTERNAL and REMOTE are operator-defined → editable and deletable.
        return (
          <Space onClick={(e) => e.stopPropagation()}>
            <Tooltip title="Preflight — verify the remote Ranger/Atlas are reachable and configured (for contexts where you configure those components yourself).">
              <Button size="small" icon={<ApiOutlined />} loading={preflightLoadingId === c.id} onClick={() => handlePreflight(c)} />
            </Tooltip>
            <Tooltip title="Edit">
              <Button size="small" icon={<EditOutlined />} onClick={() => openEdit(c)} />
            </Tooltip>
            <Popconfirm title="Delete this context?" onConfirm={() => handleDelete(c.id)}>
              <Button size="small" danger icon={<DeleteOutlined />} />
            </Popconfirm>
          </Space>
        );
      },
    },
  ];

  return (
    <div>
      <div className="page-header" style={{ display: "flex", justifyContent: "space-between", alignItems: "center" }}>
        <Title level={2}><ApiOutlined /> Platform Contexts</Title>
        <Space>
          <Button icon={<ReloadOutlined />} onClick={fetchContexts}>Refresh</Button>
          <Button type="primary" icon={<PlusOutlined />} onClick={openAdd}>Add context</Button>
        </Space>
      </div>

      <Alert
        type="info"
        showIcon
        style={{ marginBottom: 16 }}
        message="What is a platform context?"
        description={
          <span>
            A context is an ODP platform environment (Atlas, Ranger, Kerberos) that KDPS services
            integrate against. The <b>Managed</b> context is the cluster this Ambari manages — its
            endpoints and credentials are resolved live, and Ranger operations are delegated to the
            Ambari server (no admin password handled by KDPS). Add an <b>External</b> context to
            integrate with a cluster Ambari does not manage (e.g. behind Knox).
          </span>
        }
      />

      <Table
        columns={columns}
        dataSource={contexts}
        rowKey="id"
        loading={loading}
        pagination={false}
        scroll={{ x: 900 }}
        onRow={(c) => ({
          onClick: () => setDetail({ ctx: c, r: resolved[c.id] }),
          style: { cursor: "pointer" },
        })}
      />

      <Modal
        title={detail ? <span><ApiOutlined /> {detail.ctx.name}</span> : null}
        open={!!detail}
        footer={<Button onClick={() => setDetail(null)}>Close</Button>}
        onCancel={() => setDetail(null)}
        width={620}
      >
        {(detail?.r?.notices ?? []).map((n) => (
          <Alert key={n} type="warning" showIcon style={{ marginBottom: 12 }} message={n} />
        ))}
        {detail && (() => {
          const r = detail.r;
          const managed = detail.ctx.kind === "MANAGED";
          const remote = detail.ctx.kind === "REMOTE";
          const cdp = detail.ctx.kind === "CDP";
          // remote-cluster info: prefer the freshly-resolved values, fall back to the cached config.
          const ambariVersion = r?.ambariVersion || detail.ctx.config?.ambariVersion;
          const stackName = r?.stackName || detail.ctx.config?.stackName;
          const stackVersion = r?.stackVersion || detail.ctx.config?.stackVersion;
          const lastContactAt = r?.lastContactAt || detail.ctx.config?.lastContactAt;
          return (
            <Descriptions column={1} size="small" bordered>
              <Descriptions.Item label="Type">
                {managed ? <Tag color="blue">Managed</Tag>
                  : remote ? <Tag color="geekblue">Remote Ambari</Tag>
                  : cdp ? <Tag color="gold">Cloudera CDP</Tag>
                  : <Tag color="purple">External</Tag>}
              </Descriptions.Item>
              {detail.ctx.clusterName && (
                <Descriptions.Item label="Cluster">{detail.ctx.clusterName}</Descriptions.Item>
              )}
              {remote && (
                <Descriptions.Item label="Remote Ambari">
                  <Space direction="vertical" size={0}>
                    <Text copyable>{r?.remoteAmbariUrl || detail.ctx.config?.remoteAmbariUrl || "—"}</Text>
                    <Text type="secondary" style={{ fontSize: 12 }}>
                      Ambari {ambariVersion || "—"}
                      {stackName ? ` · stack ${stackName}` : ""}
                      {stackVersion ? ` (${stackVersion})` : ""}
                      {detail.ctx.config?.verifySsl === false ? " · ⚠ SSL verification off" : ""}
                    </Text>
                    {lastContactAt && (
                      <Text type="secondary" style={{ fontSize: 12 }}>
                        last contact: {new Date(lastContactAt).toLocaleString()}
                      </Text>
                    )}
                  </Space>
                </Descriptions.Item>
              )}
              {cdp && (
                <Descriptions.Item label="Cloudera Manager">
                  <Space direction="vertical" size={0}>
                    <Text copyable>{detail.ctx.config?.cmUrl || "—"}</Text>
                    <Text type="secondary" style={{ fontSize: 12 }}>
                      discovered live from CM
                      {detail.ctx.config?.verifySsl === false ? " · ⚠ SSL verification off" : ""}
                      {detail.ctx.config?.autoConfigureRemote === false ? " · manual (preflight only)" : ""}
                    </Text>
                  </Space>
                </Descriptions.Item>
              )}
              <Descriptions.Item label="Atlas">
                {r?.atlasManaged || r?.atlasUrl
                  ? <Space direction="vertical" size={0}>
                      <Text copyable>{r?.atlasUrl || "—"}</Text>
                      <Text type="secondary" style={{ fontSize: 12 }}>
                        auth: {r?.atlasAuthMode || "—"} · authorization: {r?.atlasAclMode || "—"}
                      </Text>
                    </Space>
                  : <Text type="secondary">not present</Text>}
              </Descriptions.Item>
              <Descriptions.Item label="Atlas Ranger repo">{r?.atlasRangerServiceName || "—"}</Descriptions.Item>
              <Descriptions.Item label="Ranger">
                {managed
                  ? <Text type="secondary">managed by this Ambari (policies applied server-side)</Text>
                  : <Space direction="vertical" size={0}>
                      <Text copyable>{r?.rangerUrl || detail.ctx.config?.rangerUrl || "—"}</Text>
                      <Text type="secondary" style={{ fontSize: 12 }}>
                        admin user: {r?.rangerAdminUsername || detail.ctx.config?.rangerAdminUsername || "admin"}
                        {detail.ctx.secretKeys?.includes("rangerAdminPassword") ? " · password set" : " · no password set"}
                        {detail.ctx.config?.verifySsl === false ? " · ⚠ certificate verification off" : ""}
                      </Text>
                    </Space>}
              </Descriptions.Item>
              <Descriptions.Item label="Kerberos">
                {r?.kerberosRealm ? <Tag color="geekblue">{r.kerberosRealm}</Tag> : <Text type="secondary">none</Text>}
              </Descriptions.Item>
              {detail.ctx.description && (
                <Descriptions.Item label="Description">{detail.ctx.description}</Descriptions.Item>
              )}
            </Descriptions>
          );
        })()}
      </Modal>

      <Modal
        title={editing ? `Edit context — ${editing.id}` : "Add context"}
        open={modalOpen}
        onOk={() => form.submit()}
        okText="Save"
        confirmLoading={saving}
        onCancel={() => setModalOpen(false)}
        width={940}
        destroyOnClose
      >
        {editing && (resolved[editing.id]?.notices ?? []).map((n) => (
          <Alert key={n} type="warning" showIcon style={{ marginBottom: 12 }} message={n} />
        ))}
        <Form form={form} layout="vertical" onFinish={onFinish}
          onFinishFailed={({ errorFields }) => {
            // A refused field may sit in a section that is not shown: mark those sections and open the first.
            const bad = Array.from(new Set(errorFields.map((e) => sectionOfFormItem(String(e.name[0])))));
            setSectionErrors(bad);
            if (bad.length && !bad.includes(activeSection)) setActiveSection(bad[0]);
          }}>
          <div style={{ display: "flex", gap: 20, alignItems: "flex-start" }}>
            <div role="tablist" aria-label="Context sections" style={{ flex: "0 0 190px", display: "flex", flexDirection: "column", gap: 2 }}>
              {sectionsForKind().map((section) => {
                const selected = activeSection === section.key;
                const failed = sectionErrors.includes(section.key)
                  || (section.key === "kerberos" && kdcTest?.ok === false)
                  || (section.key === "ranger" && componentCheck.Ranger?.ok === false)
                  || (section.key === "atlas" && componentCheck.Atlas?.ok === false);
                const set = sectionFilled(section.key) > 0;
                return (
                  <button key={section.key} type="button" role="tab" aria-selected={selected}
                    onClick={() => setActiveSection(section.key)}
                    style={{
                      display: "flex", alignItems: "center", justifyContent: "space-between", gap: 8,
                      padding: "8px 10px", border: 0, borderRadius: 6, cursor: "pointer", textAlign: "left",
                      font: "inherit", fontWeight: selected ? 600 : 400,
                      background: selected ? "rgba(22, 119, 255, 0.10)" : "transparent",
                      color: selected ? "#1677ff" : "inherit",
                    }}>
                    <span>{section.label}</span>
                    {failed
                      ? <Tooltip title="Needs attention"><CloseCircleFilled style={{ color: "#ff4d4f" }} /></Tooltip>
                      : set
                        ? <Tooltip title="Set"><CheckCircleFilled style={{ color: "#52c41a" }} /></Tooltip>
                        : <Tooltip title="Nothing set"><MinusCircleOutlined style={{ color: "#bfbfbf" }} /></Tooltip>}
                  </button>
                );
              })}
            </div>
            <div style={{ flex: 1, minWidth: 0, maxHeight: "62vh", overflowY: "auto", paddingRight: 8 }}>
              {renderSection("connection", (
                <>
          <Form.Item name="id" label="ID"
            rules={[{ required: true, message: "id is required" },
                    { pattern: /^[a-z0-9-]+$/, message: "lowercase letters, digits and dashes only" }]}>
            <Input placeholder="e.g. prod-atlas" disabled={!!editing} />
          </Form.Item>
          <Form.Item name="name" label="Name" rules={[{ required: true }]}>
            <Input placeholder="Human-readable name" />
          </Form.Item>
          <Form.Item name="description" label="Description">
            <Input.TextArea rows={2} />
          </Form.Item>

          <Form.Item name="kind" label="Type" initialValue="EXTERNAL"
            tooltip="External: you provide each service's endpoint and credentials. Remote Ambari: KDPS connects to another cluster's Ambari and discovers its services. CDP / Cloudera Manager: KDPS connects to a Cloudera-managed cluster's CM and discovers Hive/Ranger/Atlas automatically.">
            <Select disabled={!!editing} options={[
              { value: "EXTERNAL", label: "External — manual endpoints & credentials" },
              { value: "REMOTE", label: "Remote Ambari — connect to another cluster" },
              { value: "CDP", label: "CDP / Cloudera Manager — discover a Cloudera cluster" },
            ]} />
          </Form.Item>

          {/* REMOTE: connect to a remote cluster's Ambari; KDPS discovers its services. */}
          {watchedKind === "REMOTE" && (
            <>
              <Form.Item name="remoteAmbariUrl" label="Remote Ambari URL" rules={[{ required: true }]}
                tooltip="Base URL of the remote cluster's Ambari, e.g. https://ambari.remote.example.com:8443">
                <Input placeholder="https://ambari-host:8443" />
              </Form.Item>
              <Form.Item name="remoteUsername" label="Ambari username" rules={[{ required: true }]}>
                <Input placeholder="admin" autoComplete="off" />
              </Form.Item>
              <Form.Item name="remotePassword" label="Ambari password"
                rules={editing ? [] : [{ required: true }]}
                tooltip="Stored encrypted; never displayed or returned by the API.">
                <Input.Password placeholder={editing ? "(unchanged)" : ""} autoComplete="new-password" />
              </Form.Item>
              <Form.Item name="verifySsl" label="Verify TLS certificate" valuePropName="checked"
                initialValue={true}
                tooltip="Turn OFF to accept a self-signed / untrusted certificate on the remote Ambari, Ranger and Atlas (trust-all). Leave ON for a CA-signed certificate.">
                <Switch checkedChildren="Verify" unCheckedChildren="Ignore SSL" />
              </Form.Item>

              <Form.Item>
                <Button icon={<CloudServerOutlined />} loading={probing} onClick={doProbe}>
                  Test connection &amp; list clusters
                </Button>
              </Form.Item>
              {probeResult && (
                <Form.Item>
                  {probeResult.ok
                    ? <Alert type="success" showIcon
                        message={`Connected${probeResult.ambariVersion ? ` — Ambari ${probeResult.ambariVersion}` : ""}`}
                        description={`${probeResult.clusters?.length ?? 0} cluster(s) discovered. Pick the remote cluster below.`} />
                    : <Alert type="error" showIcon message="Connection failed" description={probeResult.error} />}
                </Form.Item>
              )}

              <Form.Item name="clusterName" label="Remote cluster name" rules={[{ required: true }]}
                tooltip="The cluster on the remote Ambari to source the context from. Run the test above to pick from the discovered list, or type it.">
                {probeResult?.ok && (probeResult.clusters?.length ?? 0) > 0
                  ? <Select showSearch placeholder="Select a discovered cluster"
                      options={(probeResult.clusters || []).map((c) => ({ value: c, label: c }))} />
                  : <Input placeholder="e.g. prod" />}
              </Form.Item>
            </>
          )}
          {/* CDP / Cloudera Manager: connect to a Cloudera cluster's CM; KDPS discovers Hive,
              Ranger and Atlas endpoints + the Kerberos realm. CM does not expose Ranger/Atlas
              admin credentials, so those are supplied here for KDPS's write paths (policies/tags). */}
          {watchedKind === "CDP" && (
            <>
              <Form.Item name="cmUrl" label="Cloudera Manager URL" rules={[{ required: true }]}
                tooltip="Base URL of Cloudera Manager, e.g. https://cm-host:7183 (TLS) or http://cm-host:7180.">
                <Input placeholder="https://cm-host:7183" />
              </Form.Item>
              <Form.Item name="cmUsername" label="CM username" rules={[{ required: true }]}>
                <Input placeholder="admin" autoComplete="off" />
              </Form.Item>
              <Form.Item name="cmPassword" label="CM password"
                rules={editing ? [] : [{ required: true }]}
                tooltip="Stored encrypted; never displayed or returned by the API.">
                <Input.Password placeholder={editing ? "(unchanged)" : ""} autoComplete="new-password" />
              </Form.Item>
              <Form.Item name="verifySsl" label="Verify TLS certificate" valuePropName="checked"
                initialValue={true}
                tooltip="Checks the certificates of Cloudera Manager, Ranger and Atlas against the Ambari truststore and the Ranger CA certificate of this context. Turn OFF only to accept a self-signed or untrusted certificate (for example the default Cloudera Manager certificate on 7183): KDPS then sends the credentials to whatever server answers.">
                <Switch checkedChildren="Verify" unCheckedChildren="Ignore SSL" />
              </Form.Item>

              <Form.Item>
                <Button icon={<CloudServerOutlined />} loading={probing} onClick={doProbeCdp}>
                  Test connection &amp; list clusters
                </Button>
              </Form.Item>
              {probeResult && (
                <Form.Item>
                  {probeResult.ok
                    ? <Alert type="success" showIcon
                        message={`Connected${probeResult.cmVersion ? ` — Cloudera Manager ${probeResult.cmVersion}` : ""}`}
                        description={`${probeResult.clusters?.length ?? 0} cluster(s) discovered. Pick the cluster below (or leave blank to use the first).`} />
                    : <Alert type="error" showIcon message="Connection failed" description={probeResult.error} />}
                </Form.Item>
              )}

              <Form.Item name="clusterName" label="Cluster name"
                tooltip="The CDP cluster to source Hive/Ranger/Atlas from. Run the test above to pick from the discovered list, type it, or leave blank to use the first cluster CM reports.">
                {probeResult?.ok && (probeResult.clusters?.length ?? 0) > 0
                  ? <Select allowClear showSearch placeholder="Select a discovered cluster (optional)"
                      options={(probeResult.clusters || []).map((c) => ({ value: c, label: c }))} />
                  : <Input placeholder="(optional — first cluster if blank)" />}
              </Form.Item>
              <Form.Item name="autoConfigureRemote" label="Auto-configure remote Ranger / Atlas"
                valuePropName="checked" initialValue={true}
                tooltip="ON: KDPS creates Ranger policies / registers Atlas federation on this remote cluster automatically. OFF: KDPS only reads properties; you configure Ranger/Atlas yourself and use the Preflight check to verify.">
                <Switch checkedChildren="Auto" unCheckedChildren="Manual (preflight only)" />
              </Form.Item>
            </>
          )}
          {watchedKind === "EXTERNAL" && (
            <Form.Item name="verifySsl" label="Verify TLS certificates" valuePropName="checked"
              initialValue={true}
              tooltip="Checks the certificates of this context's Ranger and Atlas against the Ambari truststore and the Ranger CA certificate below. Turn OFF only to accept a self-signed or untrusted certificate: KDPS then sends the administrator credentials to whatever server answers.">
              <Switch checkedChildren="Verify" unCheckedChildren="Ignore SSL" />
            </Form.Item>
          )}
                </>
              ))}
              {renderSection("kerberos")}
              {renderSection("ranger", watchedKind === "CDP" && (
                <>
              <Paragraph type="secondary" style={{ fontSize: 12, marginBottom: 8 }}>
                Cloudera Manager reports where Ranger is but not its administrator account, which KDPS needs to
                create policies. Leave blank if automatic remote configuration is off (Connection).
              </Paragraph>
              <Form.Item name="rangerAdminUsername" label="Ranger admin username">
                <Input placeholder="admin" autoComplete="off" />
              </Form.Item>
              <Form.Item name="rangerAdminPassword" label="Ranger admin password"
                tooltip="Stored encrypted; never displayed.">
                <Input.Password placeholder={editing ? "(unchanged)" : ""} autoComplete="new-password" />
              </Form.Item>
              <Form.Item name="rangerHiveService" label="Ranger Hive service (repo) name"
                tooltip="Ranger service repo for Hive on this CDP cluster. Cloudera's convention is cm_hive.">
                <Input placeholder="cm_hive" />
              </Form.Item>
                </>
              ))}
              {renderSection("atlas", watchedKind === "CDP" && (
                <>
              <Paragraph type="secondary" style={{ fontSize: 12, marginBottom: 8 }}>
                Cloudera Manager reports where Atlas is but not its administrator account, which KDPS needs to
                register tags and federation. Leave blank if automatic remote configuration is off (Connection).
              </Paragraph>
              <Form.Item name="federationUser" label="Atlas admin username">
                <Input placeholder="admin" autoComplete="off" />
              </Form.Item>
              <Form.Item name="federationPassword" label="Atlas admin password"
                tooltip="Stored encrypted; never displayed.">
                <Input.Password placeholder={editing ? "(unchanged)" : ""} autoComplete="new-password" />
              </Form.Item>
                </>
              ))}
              {renderSection("hive")}
              {renderSection("sso")}
              {renderSection("storage")}
              {renderSection("other")}
            </div>
          </div>
        </Form>
      </Modal>

      {/* Preflight results: shows whether the operator-configured remote Ranger/Atlas are reachable
          + set up correctly (relevant when auto-configuration is disabled on an external context). */}
      <Modal
        open={!!preflight}
        title="Preflight — remote component verification"
        onCancel={() => setPreflight(null)}
        footer={<Button onClick={() => setPreflight(null)}>Close</Button>}
        width={640}
      >
        {preflight && (
          <Space direction="vertical" style={{ width: "100%" }}>
            <Alert
              type={preflight.ok ? "success" : "error"}
              showIcon
              message={preflight.ok ? "All checks passed" : "Some checks failed"}
              description={
                preflight.autoConfigureRemote
                  ? "Note: auto-configuration is ENABLED for this context — KDPS configures these components during deploy. Preflight is most useful when you disable it and configure them yourself."
                  : "Auto-configuration is disabled — you configure these components; the checks below verify your setup."
              }
            />
            {preflight.error && <Alert type="error" showIcon message={preflight.error} />}
            {(preflight.checks || []).map((chk) => (
              <Descriptions key={chk.component} column={1} size="small" bordered
                title={<Space>{chk.component}{chk.skipped
                  ? <Tag>skipped</Tag>
                  : chk.ok ? <Tag color="green">OK</Tag> : <Tag color="red">FAILED</Tag>}</Space>}>
                <Descriptions.Item label="Result">{chk.message}</Descriptions.Item>
                {chk.detail && <Descriptions.Item label="Detail"><Text code>{chk.detail}</Text></Descriptions.Item>}
              </Descriptions>
            ))}
          </Space>
        )}
      </Modal>
    </div>
  );
}
