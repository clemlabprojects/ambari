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

import React, { useEffect, useMemo, useRef, useState } from 'react';
import { Alert, Button, Form, Input, Modal, Select, Space, Switch, Typography, message, Tooltip } from 'antd';
import { DeleteOutlined, PlusOutlined, ReloadOutlined, SaveOutlined } from '@ant-design/icons';
import { getSecurityConfig, getSecurityProfileUsage, getSecuritySchema, saveSecurityConfig, deleteSecurityProfile } from '../api/client';
import type { SecurityConfig, SecurityProfiles } from '../api/client';
import { buildProfileFields, isSecretSet, SECRET_SET_PLACEHOLDER, withSecretFlags } from './globalSecurityFields';
import { defaultUserSearchFilter, groupDirectoryProblem, groupDirectoryUrlWarning } from './groupDirectoryRules';
import { fieldsInErrorLine, focusFirstFieldInError, type FieldInError } from '../utils/fieldsInError';

const { Title, Text } = Typography;
const { Option } = Select;

const GlobalSecurityPage: React.FC = () => {
  const [form] = Form.useForm<SecurityConfig>();
  const [loading, setLoading] = useState(false);
  const [profiles, setProfiles] = useState<Record<string, SecurityConfig>>({});
  const [defaultProfile, setDefaultProfile] = useState<string | undefined>('default');
  const [currentProfile, setCurrentProfile] = useState<string | undefined>('default');
  const [isNewProfile, setIsNewProfile] = useState(false);
  const [schema, setSchema] = useState<any>();
  // Until the profiles load, the page does not know what is stored: saving then would write over profiles it never
  // showed, so saving and deleting wait for a load that succeeds.
  const [loadFailed, setLoadFailed] = useState(false);
  // Once Save was clicked with a field in error, the fields still in error, named beside the Save button.
  const [saveTried, setSaveTried] = useState(false);
  const [inError, setInError] = useState<FieldInError[]>([]);
  // The fields the server refused at the last Save, with the value refused: the page's own rules cannot tell whether
  // the server's reason still holds, so such a field stays red until its value is changed.
  const serverRefused = useRef<Map<string, unknown>>(new Map());
  const formArea = useRef<HTMLDivElement>(null);

  const defaultMode =
    schema?.properties?.find((p: any) => p.name === 'mode')?.default ||
    schema?.sections?.find((s: any) => s.name === 'mode')?.default ||
    'none';

  const schemaProperties = useMemo(() => {
    const props: any[] = [];
    if (Array.isArray(schema?.properties)) {
      props.push(...schema.properties);
    }
    if (Array.isArray(schema?.sections)) {
      schema.sections.forEach((section: any) => {
        const sectionProps = section?.properties || section?.fields;
        if (Array.isArray(sectionProps)) {
          props.push(...sectionProps);
        }
      });
    }
    return props.filter((prop) => prop?.name);
  }, [schema]);

  const mode = Form.useWatch('mode', form);
  const groupDirectoryUrl = Form.useWatch(['groupDirectory', 'url'], form);
  const sameAsSignIn = Form.useWatch(['groupDirectory', 'sameAsSignIn'], form);
  const oidcSource = Form.useWatch(['oidc', 'source'], form);

  const modeProperty = schemaProperties.find((prop: any) => prop.name === 'mode');
  const modeOptions = Array.isArray(modeProperty?.options)
    ? modeProperty.options
    : [
        { label: 'None', value: 'none' },
        { label: 'LDAP', value: 'ldap' },
        { label: 'Active Directory', value: 'ad' },
        { label: 'OIDC', value: 'oidc' },
      ];
  const modeLabel =
    modeOptions.find((option: any) => option?.value === mode)?.label || mode;

  const [deleteProfileLoading, setDeleteProfileLoading] = useState(false);
  const [usageModalVisible, setUsageModalVisible] = useState(false);
  const [usageReleases, setUsageReleases] = useState<string[]>([]);
  const [usageProfileLabel, setUsageProfileLabel] = useState('');

  const lookupHelmPath = (fieldPath: string, modeValue?: string) => {
    const search = (list?: any[]) => {
      if (!Array.isArray(list)) return undefined;
      const prop = list.find((p: any) => p.name === fieldPath);
      return prop?.helmPath;
    };
    let helmPath: any = search(schema?.properties);
    if (!helmPath && Array.isArray(schema?.sections)) {
      for (const section of schema.sections) {
        helmPath = search(section?.properties || section?.fields);
        if (helmPath) break;
      }
    }
    if (!helmPath) return undefined;
    if (typeof helmPath === 'string') return helmPath;
    if (modeValue && typeof helmPath === 'object') {
      return helmPath[modeValue] || helmPath[modeValue?.toLowerCase()];
    }
    return undefined;
  };

  const helmTitle = (fieldPath: string, modeValue?: string) => {
    const hp = lookupHelmPath(fieldPath, modeValue);
    // show a deterministic fallback so users always see something on hover
    return `Helm path: ${hp || `global.security.${fieldPath}`}`;
  };

  const helmMeta = (fieldPath: string, modeValue?: string) => {
    const title = helmTitle(fieldPath, modeValue);
    return title ? <Text type="secondary" style={{ fontSize: 12 }}>{title}</Text> : undefined;
  };

  const schemaFieldMatchesMode = (prop: any, modeValue?: string) => {
    if (!modeValue) return true;
    if (!Array.isArray(prop?.modes) || prop.modes.length === 0) return true;
    return prop.modes.includes(modeValue);
  };

  const buildFieldExtra = (prop: any, modeValue?: string) => {
    const items: React.ReactNode[] = [];
    if (prop?.description) {
      items.push(
        <Text key={`${prop.name}-desc`} type="secondary" style={{ fontSize: 12 }}>
          {prop.description}
        </Text>
      );
    }
    const helmInfo = helmMeta(prop?.name, modeValue);
    if (helmInfo) {
      items.push(<span key={`${prop.name}-helm`}>{helmInfo}</span>);
    }
    if (!items.length) return undefined;
    return <div style={{ display: 'flex', flexDirection: 'column', gap: 2 }}>{items}</div>;
  };

  const renderSchemaField = (prop: any, modeValue?: string, withHelmPath = true) => {
    const namePath = String(prop?.name || '').split('.').filter(Boolean);
    const label = prop?.displayName || prop?.name;
    const isBoolean = prop?.type === 'boolean';
    const isPassword = prop?.type === 'password';
    const isSelect = prop?.type === 'select';
    const required = prop?.required ? [{ required: true, message: 'Required' }] : [];
    // The directory for groups is checked at Save, field by field: the field turns red with its reason.
    const groupField = String(prop?.name || '').startsWith('groupDirectory.')
      ? String(prop.name).slice('groupDirectory.'.length) : undefined;
    const loadedProfile = currentProfile ? profiles[currentProfile] : undefined;
    const groupRules = groupField ? [({ getFieldsValue }: any) => ({
      validator: () => {
        const problem = groupDirectoryProblem(groupField, getFieldsValue(true),
          isSecretSet(loadedProfile, 'groupDirectory.bindPassword'), isSecretSet(loadedProfile, 'ldap.bindPassword'));
        return problem ? Promise.reject(new Error(problem)) : Promise.resolve();
      },
    })] : [];
    const rules = [...required, ...groupRules];
    const urlWarning = groupField === 'url' ? groupDirectoryUrlWarning(groupDirectoryUrl) : undefined;
    // Left empty, the filter is the default KDPS gives Trino for the sign-in mode: shown in the empty field.
    let input = <Input placeholder={groupField === 'userSearchFilter' ? defaultUserSearchFilter(mode) : undefined} />;
    if (isBoolean) {
      input = <Switch />;
    } else if (isPassword) {
      // The server never sends a stored secret back: the field starts blank and says whether one is stored.
      const stored = isSecretSet(currentProfile ? profiles[currentProfile] : undefined, String(prop?.name || ''));
      input = <Input.Password placeholder={stored ? SECRET_SET_PLACEHOLDER : undefined} autoComplete="new-password" />;
    } else if (isSelect) {
      input = (
        <Select>
          {(prop?.options || []).map((option: any) => (
            <Option key={option?.value ?? option?.label} value={option?.value}>
              {option?.label ?? option?.value}
            </Option>
          ))}
        </Select>
      );
    }
    return (
      <Form.Item
        key={prop?.name}
        label={label}
        name={namePath}
        rules={rules}
        tooltip={withHelmPath ? helmTitle(prop?.name, modeValue) : undefined}
        extra={withHelmPath ? buildFieldExtra(prop, modeValue) : (
          <>
            {prop?.description && <Text type="secondary" style={{ fontSize: 12 }}>{prop.description}</Text>}
            {urlWarning && <div><Text type="warning" style={{ fontSize: 12 }}>{urlWarning}</Text></div>}
          </>
        )}
        valuePropName={isBoolean ? 'checked' : undefined}
      >
        {input}
      </Form.Item>
    );
  };

  const modeFields = (prefix: string, modeValue?: string) =>
    schemaProperties.filter(
      (prop: any) =>
        String(prop?.name || '').startsWith(`${prefix}.`) &&
        schemaFieldMatchesMode(prop, modeValue)
    );

  /** A field's name as the page shows it, for the line beside the Save button. */
  const fieldLabel = (name: (string | number)[]) => {
    if (name[0] === 'mode') return 'Mode';
    if (name[0] === 'extraPropertiesList') return `Override ${Number(name[1]) + 1}`;
    const prop = schemaProperties.find((p: any) => p.name === name.join('.'));
    return String(prop?.displayName || prop?.name || name.join('.'));
  };

  /** The fields in error now, in the order of the page (antd names a field's input after its path). */
  const fieldsInError = (): FieldInError[] => form.getFieldsError()
    .filter((f) => f.errors.length > 0)
    .map((f) => ({ f, el: document.getElementById(f.name.join('_')) }))
    .sort((a, b) => (a.el && b.el && a.el !== b.el
      ? (a.el.compareDocumentPosition(b.el) & Node.DOCUMENT_POSITION_FOLLOWING ? -1 : 1) : 0))
    .map(({ f }) => ({ label: fieldLabel(f.name), reason: String(f.errors[0]) }));

  /** Save found a field in error: the first one is brought into view and focused, and the line names them. */
  const showFieldsInError = () => {
    setSaveTried(true);
    setInError(fieldsInError());
    focusFirstFieldInError(formArea.current);
  };

  /**
   * Once Save found fields in error, any change checks them again: antd checks a field again only when it is edited,
   * and the group rules read other fields (the sign-in directory for "Same directory as sign-in", the part's other
   * fields). A field corrected through another one leaves the line, and one whose reason changed is named anew.
   */
  const recheckFieldsInError = () => {
    if (!saveTried) return;
    const names = form.getFieldsError()
      .filter((f) => f.errors.length > 0)
      .map((f) => f.name)
      .filter((name) => {
        const key = name.join('.');
        return !(serverRefused.current.has(key) && serverRefused.current.get(key) === form.getFieldValue(name as any));
      });
    if (names.length) form.validateFields(names).catch(() => undefined);
  };

  // A field in error taken off the page (by Mode, the tick, or a removed override row) leaves the line with it.
  useEffect(() => {
    if (!saveTried) return;
    const now = fieldsInError();
    if (fieldsInErrorLine(now) !== fieldsInErrorLine(inError)) setInError(now);
  });

  const applyProfileToForm = (cfg?: SecurityConfig, fallbackMode?: string) => {
    // Load a profile into the form WITHOUT inheriting the previously selected one. Fields are
    // nested (e.g. ldap.adUrl -> ['ldap','adUrl']) and antd v5 setFieldsValue DEEP-MERGES, so it
    // cannot clear a leaf by passing an empty object; combined with preserve=true (the default),
    // the hidden AD/LDAP/OIDC sections keep their values when the mode changes. Without clearing,
    // "+ New profile" or switching profiles would inherit the previous profile's fields — most
    // visibly the ldap.ad* fields for an AD profile, and dangerously a bind DN/password.
    // So: reset, then explicitly blank every schema field, then overlay the target profile.
    form.resetFields();
    setSaveTried(false);
    setInError([]);
    serverRefused.current.clear();
    const fields = buildProfileFields(schemaProperties, cfg);
    const extraList = Object.entries(cfg?.extraProperties || {}).map(([key, value]) => ({
      key,
      value: value ?? '',
    }));
    form.setFieldsValue({
      ...fields,
      mode: cfg?.mode || fallbackMode || defaultMode || 'none',
      extraPropertiesList: extraList,
    });
  };

  const load = async () => {
    setLoading(true);
    try {
      const [cfg, schemaDef] = await Promise.all([
        getSecurityConfig(),
        getSecuritySchema().catch(() => undefined)
      ]);
      setSchema(schemaDef);
      const schemaDefaultMode =
        schemaDef?.properties?.find((p: any) => p.name === 'mode')?.default ||
        schemaDef?.sections?.find((s: any) => s.name === 'mode')?.default;
      setProfiles(cfg.profiles || {});
      const initial = cfg.defaultProfile || Object.keys(cfg.profiles || {})[0] || 'default';
      setDefaultProfile(cfg.defaultProfile || initial);
      const selected = initial || 'default';
      setCurrentProfile(selected);
      applyProfileToForm(cfg.profiles?.[selected], schemaDefaultMode);
      setLoadFailed(false);
    } catch (e: any) {
      setLoadFailed(true);
      message.error(e?.message || 'Failed to load security config');
    } finally {
      setLoading(false);
    }
  };

  useEffect(() => {
    load();
  }, []);

  const handleSave = async () => {
    if (loadFailed) {
      message.warning('The security profiles have not loaded. Refresh the page before saving.');
      return;
    }
    const profileName = currentProfile || 'default';
    serverRefused.current.clear();
    try {
      const values: any = await form.validateFields();
      const { extraPropertiesList, ...rest } = values;
      const extraProperties: Record<string, string> = {};
      (extraPropertiesList || []).forEach((row: any) => {
        if (row?.key) {
          extraProperties[row.key] = row.value ?? '';
        }
      });
      // A profile derived from a platform context stays one: its origin and title are not form fields.
      const loaded = profiles[profileName];
      const origin = loaded?.derivedFromContext
        ? { derivedFromContext: loaded.derivedFromContext, displayName: loaded.displayName }
        : {};
      const sent = { ...rest, extraProperties, ...origin };
      const nextProfiles = { ...profiles, [profileName]: sent };
      const payload: SecurityProfiles = {
        defaultProfile,
        profiles: nextProfiles,
        // Only the profiles this page has shown can be removed by leaving them out: one created elsewhere since
        // it loaded (a profile derived from a platform context, say) is kept.
        loadedProfiles: Object.keys(profiles),
      };
      await saveSecurityConfig(payload);
      const secretFields = schemaProperties.filter((p: any) => p?.type === 'password').map((p: any) => String(p.name));
      setProfiles({ ...profiles, [profileName]: withSecretFlags(sent, profiles[profileName], secretFields) });
      setSaveTried(false);
      setInError([]);
      message.success('Security configuration saved');
    } catch (e: any) {
      if (e?.errorFields) {
        showFieldsInError();
        return;
      }
      // A refusal of the server naming fields of the profile shown: those fields turn red with its reason, as the
      // page's own checks do. One the page does not show is said as before.
      const refused: Record<string, string> = e?.fields && e?.profile === profileName ? e.fields : {};
      const onPage = new Set(form.getFieldsError().map((f) => f.name.join('.')));
      const shown = Object.entries(refused).filter(([name]) => onPage.has(name));
      if (shown.length) {
        form.setFields(shown.map(([name, reason]) => ({ name: name.split('.') as any, errors: [String(reason)] })));
        shown.forEach(([name]) => serverRefused.current.set(name, form.getFieldValue(name.split('.') as any)));
        showFieldsInError();
        if (shown.length === Object.keys(refused).length) return;
      }
      message.error(e?.message || 'Failed to save security config');
    }
  };

  const handleDeleteProfile = async () => {
    if (!currentProfile || isNewProfile || !profiles[currentProfile]) {
      message.warning('Select an existing profile before attempting to delete.');
      return;
    }
    const profileToDelete = currentProfile;
    setDeleteProfileLoading(true);
    try {
      const usage = await getSecurityProfileUsage(profileToDelete);
      if (usage.releases?.length) {
        setUsageProfileLabel(profileToDelete);
        setUsageReleases(usage.releases);
        setUsageModalVisible(true);
        return;
      }
      Modal.confirm({
        title: `Delete security profile "${profileToDelete}"?`,
        content: (
          <span>
            This action will remove the profile permanently. Any releases tied to it will require
            a new security profile before future deploys.
          </span>
        ),
        okText: 'Delete',
        okButtonProps: { danger: true },
        onOk: async () => {
          setDeleteProfileLoading(true);
          try {
            await deleteSecurityProfile(profileToDelete);
            message.success('Security profile deleted');
            setIsNewProfile(false);
            await load();
          } catch (error: any) {
            message.error(error?.message || 'Failed to delete security profile');
          } finally {
            setDeleteProfileLoading(false);
          }
        }
      });
    } catch (error: any) {
      message.error(error?.message || 'Unable to evaluate profile usage');
    } finally {
      setDeleteProfileLoading(false);
    }
  };

  const closeUsageModal = () => {
    setUsageModalVisible(false);
    setUsageReleases([]);
    setUsageProfileLabel('');
  };

  const canDeleteProfile = Boolean(!loadFailed && currentProfile && !isNewProfile && profiles[currentProfile]);
  const usageModalTitle = usageProfileLabel ? `Profile "${usageProfileLabel}" is in use` : 'Profile in use';

  return (
    <div>
      {/* Kept in view while the page scrolls (Save brings a field in error to the middle of the screen), so that Save
          and the line naming the fields in error stay beside each other. */}
      <div
        className="page-header"
        style={{
          display: 'flex', justifyContent: 'space-between', marginBottom: 16,
          position: 'sticky', top: 0, zIndex: 10, background: 'var(--void)',
        }}
      >
        <Title level={3}>Global Security</Title>
        <Space>
          <Button icon={<ReloadOutlined />} onClick={load}>Refresh</Button>
          {saveTried && inError.length > 0 && (
            <Text type="danger" role="status" style={{ fontSize: 12 }}>{fieldsInErrorLine(inError)}</Text>
          )}
          <Button type="primary" icon={<SaveOutlined />} onClick={handleSave} loading={loading} disabled={loadFailed}>
            Save
          </Button>
          <Button
            icon={<DeleteOutlined />}
            danger
            loading={deleteProfileLoading}
            onClick={handleDeleteProfile}
            disabled={!canDeleteProfile}
          >
            Delete profile
          </Button>
        </Space>
      </div>

      <Alert
        type="info"
        showIcon
        style={{ marginBottom: 16 }}
        message="These settings apply to all Helm installs that support global security wiring (LDAP/AD/OIDC, truststore)."
      />

      {loadFailed && (
        <Alert
          type="error"
          showIcon
          style={{ marginBottom: 16 }}
          message="The security profiles could not be loaded."
          description="Saving and deleting are turned off until they load, so that no profile is overwritten or removed by mistake. Use Refresh to try again."
        />
      )}

      <div ref={formArea}>
      <Form
        form={form}
        layout="vertical"
        onFieldsChange={() => { if (saveTried) setInError(fieldsInError()); }}
        onValuesChange={recheckFieldsInError}
      >
          <div style={{ display: 'grid', gridTemplateColumns: '2fr 1fr', gap: 12 }}>
            <Form.Item label="Profile">
              <Select
                value={currentProfile}
                onChange={(val) => {
                  setIsNewProfile(false);
                  setCurrentProfile(val);
                  applyProfileToForm(profiles[val]);
                }}
                dropdownRender={(menu) => (
                  <>
                    {menu}
                    <div style={{ padding: 8 }}>
                      <Button type="link" onClick={() => { setIsNewProfile(true); setCurrentProfile(undefined); applyProfileToForm(undefined); }}>
                        + New profile
                      </Button>
                    </div>
                  </>
                )}
              >
                {Object.keys(profiles).map((p) => (
                  <Option key={p} value={p}>{p}</Option>
                ))}
              </Select>
            </Form.Item>
            {isNewProfile && (
              <Form.Item label="New Profile Name" required>
                <Input
                  placeholder="e.g. ldap-corp"
                  value={currentProfile}
                  onChange={(e) => setCurrentProfile(e.target.value)}
                />
              </Form.Item>
            )}
          </div>

          {currentProfile && profiles[currentProfile]?.derivedFromContext && (
            <Alert
              type="info"
              showIcon
              style={{ marginBottom: 16 }}
              message="This profile follows the platform context's sign-in settings."
              description="Changes to its sign-in settings here are replaced when KDPS reads the context again. Its directory for groups is yours and is kept."
            />
          )}

          <Form.Item label="Set as Default" valuePropName="checked">
            <Switch
              checked={defaultProfile === currentProfile}
              onChange={(checked) => {
                if (checked && currentProfile) {
                    setDefaultProfile(currentProfile);
                }
              }}
            />
          </Form.Item>

          <Form.Item
            label="Mode"
            name="mode"
            initialValue="none"
            rules={[{ required: true, message: 'Required' }]}
            tooltip={helmTitle('mode')}
            extra={helmMeta('mode')}
          >
            <Select>
              {modeOptions.map((option: any) => (
                <Option key={option?.value ?? option?.label} value={option?.value}>
                  {option?.label ?? option?.value}
                </Option>
              ))}
            </Select>
          </Form.Item>

          {(mode === 'ldap' || mode === 'ad') && (
            <div style={{ marginBottom: 16 }}>
              <Title level={4} style={{ marginBottom: 8 }}>{modeLabel || (mode === 'ad' ? 'Active Directory' : 'LDAP')}</Title>
              {modeFields('ldap', mode).map((prop: any) => renderSchemaField(prop, mode))}
            </div>
          )}

          {mode === 'oidc' && (
            <div style={{ marginBottom: 16 }}>
              <Title level={4} style={{ marginBottom: 8 }}>{modeLabel || 'OIDC'}</Title>
              {modeFields('oidc', mode)
                .filter((prop: any) => {
                  // Hide clientId/clientSecret/audience for internal source (Ambari auto-registers, and sets the audience)
                  // and the endpoints of a provider that is not Keycloak
                  const isExternalOnly = ['oidc.clientId', 'oidc.clientSecret', 'oidc.audience', 'oidc.jwksUri',
                    'oidc.authorizationUrl', 'oidc.tokenUrl', 'oidc.discoveryUri', 'oidc.clientType'].includes(prop.name);
                  if (isExternalOnly) return (oidcSource ?? 'internal') === 'external';
                  return true;
                })
                .map((prop: any) => renderSchemaField(prop, mode))}
            </div>
          )}

          <div style={{ marginBottom: 16 }}>
            <Title level={4} style={{ marginBottom: 8 }}>Directory for groups (optional)</Title>
            <Text type="secondary">
              Where Trino reads people&apos;s groups, whatever the sign-in mode (never from Ranger&apos;s user store). Left
              empty, and without &quot;Same directory as sign-in&quot;, Trino has no source of groups: rules given to a
              group match nobody. Clearing every field but the password empties it and deletes the stored password.
            </Text>
            {modeFields('groupDirectory', mode)
              .filter((prop: any) => !(sameAsSignIn && mode === 'ldap') || prop.name === 'groupDirectory.sameAsSignIn')
              .map((prop: any) => renderSchemaField(prop, mode, false))}
          </div>

          <div style={{ marginBottom: 16 }}>
            <Title level={4} style={{ marginBottom: 8 }}>Truststore (optional)</Title>
            {modeFields('tls', mode).map((prop: any) => renderSchemaField(prop, mode))}
          </div>

          <div style={{ marginBottom: 16 }}>
            <Title level={4} style={{ marginBottom: 8 }}>Advanced overrides</Title>
            <Text type="secondary">Add extra Helm overrides (helm path → value) shared across charts.</Text>
            <div>
              <Text type="secondary">
                New schema fields still require a backend rebuild unless you add them here as overrides.
              </Text>
            </div>
            <Form.List name="extraPropertiesList">
              {(fields, { add, remove }) => (
                <>
                  {fields.map((field) => (
                    <Space key={field.key} align="baseline" style={{ display: 'flex', marginBottom: 8 }}>
                      <Form.Item
                        {...field}
                        name={[field.name, 'key']}
                        rules={[{ required: true, message: 'Path is required' }]}
                      >
                        <Tooltip title="Helm path for override">
                          <Input placeholder="helm path e.g. global.security.auth.ldap.custom" />
                        </Tooltip>
                      </Form.Item>
                      <Form.Item
                        {...field}
                        name={[field.name, 'value']}
                      >
                        <Input placeholder="value" />
                      </Form.Item>
                      <Button icon={<DeleteOutlined />} onClick={() => remove(field.name)} />
                    </Space>
                  ))}
                  <Button type="dashed" icon={<PlusOutlined />} onClick={() => add()} block>
                    Add override
                  </Button>
                </>
              )}
            </Form.List>
          </div>
        </Form>
      </div>
        <Modal
          title={usageModalTitle}
          open={usageModalVisible}
          onCancel={closeUsageModal}
          footer={[
            <Button key="close" onClick={closeUsageModal}>
              Close
            </Button>
          ]}
          destroyOnClose
        >
          <Alert
            type="warning"
            showIcon
            message={`The profile "${usageProfileLabel || 'selected'}" is still referenced.`}
            description="Please reassign those releases before removing the profile."
            style={{ marginBottom: 16 }}
          />
          <ul style={{ margin: 0, paddingLeft: 20 }}>
            {usageReleases.map((release) => (
              <li key={release}>{release}</li>
            ))}
          </ul>
        </Modal>
    </div>
  );
};

export default GlobalSecurityPage;
