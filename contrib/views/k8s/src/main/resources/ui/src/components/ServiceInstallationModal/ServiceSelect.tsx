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

import React, { useEffect, useState } from 'react';
import { Form, Select, AutoComplete, Button, Divider, Space, Typography } from 'antd';
import { fieldNotes, moreHelpTooltip } from './moreHelp';
import { PlusOutlined } from '@ant-design/icons';
import type { ClusterService } from '../../types/ServiceTypes';
import { getClusterServices, getDiscoveredK8sServices, getDiscoveredK8sSecrets, getDiscoveredClusterIssuers, getDiscoveredSecretStores, getMonitoringDiscovery, getKedaDiscovery } from '../../api/client';
import { useNavigate } from 'react-router-dom';
import { useClusterStatus } from '../../context/ClusterStatusContext';
import { useTargetCluster } from '../../context/TargetClusterContext';
import { UpgradeModeContext } from './fieldSync';

const { Option } = Select;
const { Text } = Typography;

// `auto` is true when the choice was made by `autoSelectSingle`, not by the operator; the handler returns false to
// decline it (the picker then stays empty).
type ServiceSelectProps = { field: any; onValueSelect?: (value: any, auto?: boolean) => boolean | void; rules?: any[] };

const ServiceSelect: React.FC<ServiceSelectProps> = ({ field, onValueSelect, rules }) => {
  const [services, setServices] = useState<ClusterService[]>([]);
  const [isLoading, setIsLoading] = useState(false);
  const navigate = useNavigate();
  // Re-fetch these cluster-discovered lists (secrets, cert-manager issuers, secret stores, services)
  // whenever the cluster connection is restored. Without this dependency the fetch is mount-only, so a
  // resource created — or a connection repaired — after the picker first rendered would never appear
  // until a full browser refresh (the reported "step 3 shows nothing until I reload" bug).
  const { connectionEpoch } = useClusterStatus();
  // Discovered on the cluster the wizard deploys to.
  const cluster = useTargetCluster();

  // The deploy target namespace, carried in this wizard form's initialValues (set on the General step).
  // A label-less "secret-discovery" field lists the secrets in THIS namespace so an operator can pick a
  // hand-created one — e.g. an external Kerberos keytab Secret that carries no KDPS label.
  const form = Form.useFormInstance();
  const watchedNamespace = Form.useWatch(['namespace'], form);
  const targetNamespace = watchedNamespace
    ?? (form && typeof form.getFieldValue === 'function' ? form.getFieldValue('namespace') : undefined);

  // Parse lookupLabel to see if this is a configuration lookup
  // e.g. "ambari.clemlab.com/config-type=superset-python"
  const isConfigLookup = field.lookupLabel?.includes('config-type');

  const fetchServices = () => {
    setIsLoading(true);
    let promise;
    if (field.type === 'service-select' || field.type === 'hadoop-discovery') {
      if (!field.serviceType) {
        console.warn('service-select called without serviceType');
        setServices([]);
        setIsLoading(false);
        return;
      }
      promise = getClusterServices(field.serviceType);
    } else if (field.type === 'monitoring-discovery') {
      promise = getMonitoringDiscovery(cluster).then((res) => {
        // The endpoint returns a monitoring stack {namespace, release, url} only when one is discovered;
        // otherwise it returns a bootstrap-state object ({state, message}) with no release/namespace.
        // Only surface an option when we actually found a stack — otherwise the selector must be empty
        // (previously this rendered a bogus "undefined (undefined)" entry).
        if (!res || !res.release || !res.namespace) return [];
        return [{ label: `${res.release} (${res.namespace})`, value: JSON.stringify(res) }];
      }).catch(() => []);
    } else if (field.type === 'keda-discovery') {
      promise = getKedaDiscovery(cluster).then((res) => {
        // Only offer an option when a KEDA operator is actually present. The label distinguishes an
        // OLM/OpenShift operator (no Helm release) from a Helm-installed one.
        if (!res || !res.present) return [];
        const where = res.namespace ? ` (${res.namespace})` : '';
        const kind = res.source === 'olm' ? 'OpenShift operator' : res.release ? `release ${res.release}` : 'operator';
        return [{ label: `KEDA — ${kind}${where}`, value: JSON.stringify(res) }];
      }).catch(() => []);
    } else if (field.type === 'secret-discovery') {
      // Dropdown populated from Kubernetes Secrets. Two modes, both returning the {label, value} shape
      // ServiceSelect renders:
      //  - WITH lookupLabel  -> labelled secrets across namespaces (e.g. the Company CA picker in
      //    ambari-pki).
      //  - WITHOUT lookupLabel -> every user-selectable secret in the DEPLOY namespace, so an operator
      //    can pick a hand-created one (e.g. an external Kerberos keytab Secret). This is the case the
      //    external-keytab field needs; previously it bailed out and the dropdown was always empty.
      if (field.lookupLabel) {
        promise = getDiscoveredK8sSecrets(field.lookupLabel, undefined, cluster);
      } else if (targetNamespace) {
        promise = getDiscoveredK8sSecrets(undefined, targetNamespace, cluster);
      } else {
        // Namespace not chosen yet (operator hasn't completed the General step) — nothing to list.
        console.warn('secret-discovery: no lookupLabel and no target namespace yet; leaving the picker empty');
        setServices([]);
        setIsLoading(false);
        return;
      }
    } else if (field.type === 'cluster-issuer-discovery') {
      // cert-manager.io ClusterIssuer / Issuer picker. Backend filters to Ready=True
      // by default; surface the issuer type (ca / acme / vault / selfSigned) in the
      // label so operators can pick the right one at a glance.
      promise = getDiscoveredClusterIssuers(false, cluster);
    } else if (field.type === 'secret-store-discovery') {
      // external-secrets.io SecretStore / ClusterSecretStore picker. Label embeds the
      // provider type (vault / aws / gcp / azurekv / kubernetes / ...).
      promise = getDiscoveredSecretStores(false, cluster);
    } else {
      if (!field.lookupLabel) {
        console.warn('k8s-discovery called without lookupLabel');
        setServices([]);
        setIsLoading(false);
        return;
      }
      promise = getDiscoveredK8sServices(field.lookupLabel, cluster);
    }

    promise
        .then(setServices)
        .catch(console.error)
        .finally(() => setIsLoading(false));
  };

  useEffect(() => {
    fetchServices();
  }, [field.lookupLabel, field.serviceType, field.type, connectionEpoch, targetNamespace, cluster]);

  // `autoSelectSingle`: when discovery finds exactly one result and nothing is chosen yet, choose it, so what was
  // found fills its fields (and fields only needed when nothing was found can hide).
  // Never while upgrading: the deployed values win over what discovery finds now.
  const upgrading = React.useContext(UpgradeModeContext);
  useEffect(() => {
    if (!field.autoSelectSingle || upgrading || services.length !== 1 || !form) return;
    const name = field.name.replace(/\\\./g, '__DOT__').split('.').map((p: string) => p.replace(/__DOT__/g, '.'));
    const current = form.getFieldValue(name);
    if (current != null && String(current) !== '') return;
    if (onValueSelect && onValueSelect(services[0].value, true) === false) return;
    form.setFieldValue(name, services[0].value);
  }, [services, upgrading]);

  // Handler for "Create New" button
  const handleCreateNew = () => {
    // We navigate to the management page.
    // Ideally, pass state to open the modal automatically.
    navigate('/managed-configs', {
      state: {
        openCreate: true,
        // Try to guess type from label if possible, or let user pick
        suggestedType: isConfigLookup ? extractConfigType(field.lookupLabel) : undefined
      }
    });
  };

  const nameParts = field.name.replace(/\\\./g, '__DOT__').split('.').map((p: string) => p.replace(/__DOT__/g, '.'));

  // freeform: true → AutoComplete (discovered options as suggestions + free text input)
  if (field.freeform) {
    return (
      <Form.Item name={nameParts} label={field.label} tooltip={moreHelpTooltip(field)} extra={fieldNotes(field.consequence, field.notice)} rules={rules}>
        <AutoComplete
          options={services.map(s => ({ label: s.label, value: s.value }))}
          allowClear
          placeholder={isLoading ? 'Discovering...' : 'http://host:8181'}
          onChange={(val) => { if (onValueSelect) onValueSelect(val); }}
        />
      </Form.Item>
    );
  }

  return (
      <Form.Item name={nameParts} label={field.label} tooltip={moreHelpTooltip(field)} extra={fieldNotes(field.consequence, field.notice)} rules={rules}>
        <Select
            loading={isLoading}
            allowClear
            // `multiple`: several resources may be picked (e.g. the Secrets holding Trino catalog credentials); the
            // value is then their list.
            mode={field.multiple ? 'multiple' : undefined}
            placeholder={isLoading ? 'Loading...' : 'Select...'}
            onChange={(val) => {
              if (onValueSelect) {
                const svc = services.find(s => s.value === val);
                onValueSelect(svc ?? val);
              }
            }}
            dropdownRender={(menu) => (
                <>
                  {menu}
                  {isConfigLookup && (
                      <>
                        <Divider style={{ margin: '8px 0' }} />
                        <Space style={{ padding: '0 8px 4px' }}>
                          <Button type="text" block icon={<PlusOutlined />} onClick={handleCreateNew}>
                            Create New Profile
                          </Button>
                        </Space>
                      </>
                  )}
                </>
            )}
        >
          {services.map(s => (
              <Option key={s.value} value={s.value}>
                {/* Show "Default" tag if applicable */}
                <Space>
                  {s.label}
                  {s.label.toLowerCase().includes('default') && <Text type="secondary" style={{fontSize: 10}}>(Default)</Text>}
                </Space>
              </Option>
          ))}
        </Select>
      </Form.Item>
  );
};

// Helper to extract "superset-python" from "ambari.../config-type=superset-python"
function extractConfigType(labelSelector: string): string | undefined {
  const match = labelSelector.match(/config-type=([^,]+)/);
  return match ? match[1] : undefined;
}

export default ServiceSelect;
