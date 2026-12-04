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

import React, { useCallback, useEffect, useMemo, useState } from 'react';
import { Select, Space, Table, Tag, Typography, Button, Modal, Spin, Input, Dropdown, message, Tabs, Tooltip, Switch, Alert, Checkbox } from 'antd';
import { useLocation, useNavigate } from 'react-router-dom';
import type { MenuProps } from 'antd';
import {
  getNamespaces,
  getPods,
  getServices,
  getPodLogs,
  getNamespaceEvents,
  getPodEvents,
  describePod,
  describeService,
  deletePod,
  restartPod,
  listDeployments,
  listConfigMaps,
  listIngresses,
  listRoutes,
  type DeploymentRow,
  type ConfigMapRow,
  type IngressRow,
  type RouteRow,
} from '../api/client';
import { useCapabilities } from '../components/ServiceInstallationModal/capabilities';
import type { KubeNamespace, KubePod, KubeService, KubeEvent } from '../types/KubeTypes';
import { useNamespace, ALL_NAMESPACES } from '../context/NamespaceContext';
import { useViewedCluster } from '../context/ViewedClusterContext';
import { usePermissions } from '../hooks/usePermissions';
import { DownloadOutlined } from '@ant-design/icons';
import { ReloadOutlined } from '@ant-design/icons';
import { startVisibleInterval } from '../utils/visibleInterval';

const { Option } = Select;

/** A pod being deleted stays Terminating until its containers have stopped. */
const isTerminating = (pod: KubePod): boolean => !!pod.deletionTimestamp;

/** What the operator is told before a pod is restarted or deleted: where it is, and what it may cost. */
const podShutdownNotice = (pod: KubePod, action: 'restarted' | 'deleted'): React.ReactNode => (
  <Space direction="vertical" size={8}>
    <span>
      Pod <Typography.Text code>{pod.name}</Typography.Text> in namespace <Typography.Text code>{pod.namespace}</Typography.Text> will
      be {action}. It is given its own shutdown time to stop cleanly before it is killed.
    </span>
    {pod.ownerKind === 'StatefulSet' && (
      <Alert
        type="warning"
        showIcon
        message="This pod belongs to a StatefulSet, typically a database or another stateful service. It is recreated with the same name and storage, and the service it provides is unavailable meanwhile."
      />
    )}
    {isTerminating(pod) && (
      <Alert type="info" showIcon message="This pod is already shutting down." />
    )}
  </Space>
);

/**
 * Workloads explorer: namespaces, pods, services, events.
 * Mirrors a lightweight subset of the OpenShift console.
 */
const WorkloadsPage: React.FC = () => {
  const location = useLocation();
  const navigate = useNavigate();
  // Logs, descriptions, restarts and deletes need the operator role; read-only users keep the events.
  const { permissions } = usePermissions();
  const canWrite = !!permissions?.canWrite;
  const [namespaces, setNamespaces] = useState<KubeNamespace[]>([]);
  const [namespace, setNamespace] = useState<string>();
  const [pods, setPods] = useState<KubePod[]>([]);
  const [services, setServices] = useState<KubeService[]>([]);
  const [loadingPods, setLoadingPods] = useState(false);
  const [loadingSvc, setLoadingSvc] = useState(false);
  const [labelSelector, setLabelSelector] = useState<string>('');
  const [logsVisible, setLogsVisible] = useState(false);
  const [logContent, setLogContent] = useState<string>('');
  const [logTitle, setLogTitle] = useState<string>('');
  const [logPod, setLogPod] = useState<KubePod | undefined>(undefined);
  const [logLoading, setLogLoading] = useState(false);
  const [logContainer, setLogContainer] = useState<string | undefined>(undefined);
  const [namespaceEvents, setNamespaceEvents] = useState<KubeEvent[]>([]);
  const [namespaceEventsLoading, setNamespaceEventsLoading] = useState(false);
  const [podEvents, setPodEvents] = useState<KubeEvent[]>([]);
  const [podEventsLoading, setPodEventsLoading] = useState(false);
  const [describeVisible, setDescribeVisible] = useState(false);
  const [describeTitle, setDescribeTitle] = useState('');
  const [describeContent, setDescribeContent] = useState('');
  const [describeLoading, setDescribeLoading] = useState(false);
  const [podEventsVisible, setPodEventsVisible] = useState(false);
  const [podEventsFor, setPodEventsFor] = useState<string | undefined>(undefined);
  const [activeTab, setActiveTab] = useState<string>('pods');
  const [autoRefreshWorkloads, setAutoRefreshWorkloads] = useState(true);
  // Sync the page-level namespace with the topbar global selector so changing
  // it once (in the topbar) updates every namespace-scoped page including
  // this one. The page keeps its own state because the user can still drill
  // into a single namespace from the in-page Select for ad-hoc queries.
  const { namespace: globalNamespace } = useNamespace();
  // The workloads shown are those of the cluster chosen in the top bar.
  const { cluster } = useViewedCluster();
  // Tab data sets fetched lazily; we only call the listing endpoint when the
  // operator actually opens the tab (avoids cluster-wide list spam on first paint).
  const [deployments, setDeployments] = useState<DeploymentRow[]>([]);
  const [deploymentsLoading, setDeploymentsLoading] = useState(false);
  const [configMaps, setConfigMaps] = useState<ConfigMapRow[]>([]);
  const [configMapsLoading, setConfigMapsLoading] = useState(false);
  const [ingresses, setIngresses] = useState<IngressRow[]>([]);
  const [ingressesLoading, setIngressesLoading] = useState(false);
  // OpenShift Routes — shown as their own tab only when the detected platform is OpenShift
  // (charts emit Routes instead of Ingresses there; this is where the deployed UI URL lives).
  const isOpenShift = useCapabilities()?.platform === 'openshift';
  const [routes, setRoutes] = useState<RouteRow[]>([]);
  const [routesLoading, setRoutesLoading] = useState(false);

  useEffect(() => {
    // Initial namespace fetch and default selection (prefer nav state/query when present)
    const stateNs = (location.state as any)?.namespace as string | undefined;
    const stateSelector = (location.state as any)?.labelSelector as string | undefined;
    const query = new URLSearchParams(location.search);
    const qsNs = query.get('namespace') || undefined;
    const qsSelector = query.get('labelSelector') || undefined;
    const requestedNs = stateNs || qsNs;
    const initialSelector = stateSelector || qsSelector;
    if (initialSelector) {
      setLabelSelector(initialSelector);
    }
    void (async () => {
      try {
        const ns = await getNamespaces(cluster);
        setNamespaces(ns);
        if (!ns || ns.length === 0) {
          setNamespace(undefined);
          return;
        }
        setNamespace(prev => {
          // 1) If a namespace was explicitly requested (via navigation or query) and exists, honor it.
          if (requestedNs && ns.some(n => n.name === requestedNs)) {
            return requestedNs;
          }
          // 2) Otherwise, keep the currently selected namespace if it is still valid.
          if (prev && ns.some(n => n.name === prev)) {
            return prev;
          }
          // 3) Fallback to the first namespace from the API.
          return ns[0].name;
        });
      } catch (err) {
        console.error(err);
      }
    })();
  }, [location, cluster]);

  const refreshAll = useCallback(() => {
    if (!namespace) return;
    setLoadingPods(true);
    void getPods(namespace, labelSelector || undefined, cluster)
      .then(setPods)
      .finally(() => setLoadingPods(false));

    setLoadingSvc(true);
    void getServices(namespace, labelSelector || undefined, cluster)
      .then(setServices)
      .finally(() => setLoadingSvc(false));
    setNamespaceEventsLoading(true);
    void getNamespaceEvents(namespace, cluster)
      .then(setNamespaceEvents)
      .finally(() => setNamespaceEventsLoading(false));
  }, [namespace, labelSelector, cluster]);

  useEffect(() => {
    refreshAll();
  }, [refreshAll]);

  useEffect(() => {
    if (!autoRefreshWorkloads) return undefined;
    // Only while the tab is visible: a hidden tab polls nothing and catches up when shown again.
    return startVisibleInterval(() => {
      refreshAll();
    }, 30_000);
  }, [autoRefreshWorkloads, refreshAll]);

  const showDescribe = async (kind: 'pod' | 'service', name: string) => {
    if (!namespace) return;
    setDescribeVisible(true);
    setDescribeLoading(true);
    setDescribeTitle(`${kind === 'pod' ? 'Pod' : 'Service'}: ${name}`);
    try {
      const content = kind === 'pod' ? await describePod(namespace, name, cluster) : await describeService(namespace, name, cluster);
      setDescribeContent(content);
    } catch (err: any) {
      setDescribeContent(err?.message || 'Failed to load describe');
    } finally {
      setDescribeLoading(false);
    }
  };

  const showPodEvents = async (podName: string) => {
    if (!namespace) return;
    setPodEventsLoading(true);
    setPodEventsFor(podName);
    setPodEventsVisible(true);
    try {
      const ev = await getPodEvents(namespace, podName, cluster);
      setPodEvents(ev);
    } catch (err) {
      message.error('Failed to load pod events');
    } finally {
      setPodEventsLoading(false);
    }
  };

  const onDeletePod = async (podName: string, force: boolean) => {
    if (!namespace) return;
    try {
      // Without a grace period the pod shuts down within its own, so its preStop hook and database shutdown run;
      // only a pod that is already Terminating can be forced out.
      await deletePod(namespace, podName, force ? 0 : undefined, force, cluster);
      message.success('Pod delete requested');
      void getPods(namespace, labelSelector || undefined, cluster).then(setPods);
    } catch (err: any) {
      message.error(err?.message || 'Delete failed');
    }
  };

  const onRestartPod = async (podName: string) => {
    if (!namespace) return;
    try {
      await restartPod(namespace, podName, cluster);
      message.success('Restart requested');
      // Refresh immediately to pick up new pod names after restart
      void getPods(namespace, labelSelector || undefined, cluster).then(setPods);
      setNamespaceEventsLoading(true);
      void getNamespaceEvents(namespace, cluster).then(setNamespaceEvents).finally(() => setNamespaceEventsLoading(false));
    } catch (err: any) {
      message.error(err?.message || 'Restart failed');
    }
  };

  const confirmRestartPod = (row: KubePod) => {
    Modal.confirm({
      title: `Restart pod ${row.name}?`,
      content: podShutdownNotice(row, 'restarted'),
      okText: 'Restart',
      okButtonProps: { danger: true },
      cancelText: 'Cancel',
      onOk: () => onRestartPod(row.name),
    });
  };

  const confirmDeletePod = (row: KubePod) => {
    const terminating = isTerminating(row);
    // Only a pod that is already Terminating can be forced out; the choice is read when the operator confirms.
    let force = false;
    Modal.confirm({
      title: `Delete pod ${row.name}?`,
      content: (
        <>
          {podShutdownNotice(row, 'deleted')}
          {terminating && (
            <Checkbox style={{ marginTop: 12 }} onChange={(e) => { force = e.target.checked; }}>
              Force delete (no grace period)
            </Checkbox>
          )}
        </>
      ),
      okText: 'Delete',
      okButtonProps: { danger: true },
      cancelText: 'Cancel',
      onOk: () => onDeletePod(row.name, force),
    });
  };

  const readyRatio = (p: KubePod): string => {
    const total = p.containers?.length || 0;
    const ready = p.containers?.filter(c => c.ready).length || 0;
    return `${ready}/${total}`;
  };

  const fetchLogs = async (p: KubePod, container?: string) => {
    setLogLoading(true);
    try {
      let logs = await getPodLogs(p.namespace, p.name, container, 500, cluster);
      if (!logs) {
        logs = await getPodLogs(p.namespace, p.name, container, undefined, cluster);
      }
      setLogContent(logs);
    } catch (err: any) {
      setLogContent(err?.message || 'Failed to load logs');
    } finally {
      setLogLoading(false);
    }
  };

  const openLogs = async (p: KubePod, container?: string) => {
    const defaultContainer = container || p.containers?.[0]?.name;
    setLogTitle(`${p.name} (${p.namespace})`);
    setLogContainer(defaultContainer);
    setLogPod(p);
    setLogsVisible(true);
    void fetchLogs(p, defaultContainer);
  };

  const downloadLogs = () => {
    const blob = new Blob([logContent || ''], { type: 'text/plain;charset=utf-8' });
    const url = window.URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = `${logTitle || 'pod-logs'}.log`;
    document.body.appendChild(a);
    a.click();
    a.remove();
    window.URL.revokeObjectURL(url);
  };

  // Keep URL in sync for bookmarking/link sharing
  useEffect(() => {
    const params = new URLSearchParams();
    if (namespace) params.set('namespace', namespace);
    if (labelSelector) params.set('labelSelector', labelSelector);
    navigate({ pathname: location.pathname, search: params.toString() }, { replace: true });
  }, [namespace, labelSelector, navigate, location.pathname]);

  // If pods changed and the currently viewed pod disappeared (after restart/delete), close the log modal
  useEffect(() => {
    if (logPod && !pods.find(p => p.name === logPod.name && p.namespace === logPod.namespace)) {
      setLogsVisible(false);
      setLogPod(undefined);
      setLogContent('');
    }
  }, [pods, logPod]);

  // Reusable pod action menu to shrink column width
  const podActionItems = useMemo(
    () => (row: KubePod): MenuProps['items'] => (canWrite ? [
      { key: 'logs', label: 'Logs', onClick: () => openLogs(row, row.containers?.[0]?.name) },
      { key: 'describe', label: 'Describe', onClick: () => showDescribe('pod', row.name) },
      { key: 'events', label: 'Events', onClick: () => showPodEvents(row.name) },
      { type: 'divider' as const },
      { key: 'restart', label: <span style={{ color: '#d46b08' }}>Restart</span>, onClick: () => confirmRestartPod(row) },
      { key: 'delete', label: <span style={{ color: '#a8071a' }}>Delete</span>, onClick: () => confirmDeletePod(row) }
    ] : [
      { key: 'events', label: 'Events', onClick: () => showPodEvents(row.name) },
    ]),
    [labelSelector, namespace, canWrite]
  );

  // Columns for the pods table (lightweight status similar to OpenShift pod list)
  const podColumns = [
    { title: 'Name', dataIndex: 'name', render: (v: string) => <Typography.Text code>{v}</Typography.Text> },
    { title: 'Status', dataIndex: 'phase', render: (v: string, row: KubePod) => isTerminating(row)
      ? <Tag color="orange">Terminating</Tag>
      : <Tag color={v === 'Running' ? 'green' : v === 'Pending' ? 'blue' : 'red'}>{v || 'Unknown'}</Tag> },
    { title: 'Ready', dataIndex: 'containers', render: (_: any, row: KubePod) => readyRatio(row) },
    { title: 'Restarts', dataIndex: 'containers', render: (_: any, row: KubePod) => row.containers?.reduce((sum, c) => sum + (c.restartCount || 0), 0) ?? 0 },
    { title: 'Node', dataIndex: 'nodeName' },
    { title: 'IP', dataIndex: 'podIP' },
    { title: 'Start', dataIndex: 'startTime' },
    { title: 'Actions', render: (_: any, row: KubePod) => (
      <Dropdown menu={{ items: podActionItems(row) }} placement="bottomLeft" trigger={['click']}>
        <Button size="small" className="action-button" style={{ background: '#fff' }}>Actions</Button>
      </Dropdown>
    )}
  ];

  // Columns for the services table
  const serviceColumns = [
    { title: 'Name', dataIndex: 'name', render: (v: string) => <Typography.Text code>{v}</Typography.Text> },
    { title: 'Type', dataIndex: 'type' },
    { title: 'Cluster IP', dataIndex: 'clusterIP' },
    { title: 'Ports', dataIndex: 'ports', render: (p: Record<string, number>) => p ? Object.entries(p).map(([n, val]) => <Tag key={n}>{n}:{val}</Tag>) : '—' },
    { title: 'Labels', dataIndex: 'labels', render: (lbls: Record<string,string>) => lbls ? Object.entries(lbls).map(([k,v]) => <Tag key={k}>{k}={v}</Tag>) : '—' },
    {
      title: 'Actions',
      render: (_: any, row: KubeService) => (canWrite ? (
        <Space size="small">
          <Button size="small" onClick={() => showDescribe('service', row.name)}>Describe</Button>
        </Space>
      ) : null)
    }
  ];

  const namespaceColumns = [
    { title: 'Name', dataIndex: 'name', render: (v: string) => <Typography.Text code>{v}</Typography.Text> },
    { title: 'Status', dataIndex: 'phase' },
  ];

  // Lazy-load the new browse tabs only when they're opened or the namespace
  // changes. The backend supports cluster-wide listing (?namespace=* / blank)
  // but for performance reasons we still pass the chosen namespace when one
  // is set in the page-level Select.
  const namespaceForList = namespace || (globalNamespace !== ALL_NAMESPACES ? globalNamespace : undefined);

  useEffect(() => {
    if (activeTab !== 'deployments') return;
    setDeploymentsLoading(true);
    listDeployments(namespaceForList, cluster).then(setDeployments).catch(() => setDeployments([])).finally(() => setDeploymentsLoading(false));
  }, [activeTab, namespaceForList, cluster]);

  useEffect(() => {
    if (activeTab !== 'configmaps') return;
    setConfigMapsLoading(true);
    listConfigMaps(namespaceForList, cluster).then(setConfigMaps).catch(() => setConfigMaps([])).finally(() => setConfigMapsLoading(false));
  }, [activeTab, namespaceForList, cluster]);

  useEffect(() => {
    if (activeTab !== 'ingresses') return;
    setIngressesLoading(true);
    listIngresses(namespaceForList, cluster).then(setIngresses).catch(() => setIngresses([])).finally(() => setIngressesLoading(false));
  }, [activeTab, namespaceForList, cluster]);

  useEffect(() => {
    // Eager-load Routes on OpenShift (not gated on the active tab) so the tab's count badge is
    // correct on arrival — e.g. when navigating in from a release — instead of showing 0 until clicked.
    if (!isOpenShift) return;
    setRoutesLoading(true);
    listRoutes(namespaceForList, cluster).then(setRoutes).catch(() => setRoutes([])).finally(() => setRoutesLoading(false));
  }, [namespaceForList, isOpenShift, cluster]);

  const deploymentColumns = [
    { title: 'Namespace', dataIndex: 'namespace', sorter: (a: DeploymentRow, b: DeploymentRow) => (a.namespace || '').localeCompare(b.namespace || '') },
    { title: 'Name', dataIndex: 'name', render: (v: string) => <Typography.Text code>{v}</Typography.Text> },
    {
      title: 'Ready',
      key: 'ready',
      width: 100,
      render: (_: any, row: DeploymentRow) => {
        const ready = row.readyReplicas ?? 0;
        const total = row.replicas ?? 0;
        const ok = ready === total && total > 0;
        return <Tag color={ok ? 'green' : ready === 0 ? 'red' : 'orange'} style={{ margin: 0 }}>{`${ready}/${total}`}</Tag>;
      },
    },
    { title: 'Image', dataIndex: 'image', ellipsis: true, render: (v: string) => v ? <Typography.Text style={{ fontSize: 11 }}>{v}</Typography.Text> : null },
    { title: 'Age', dataIndex: 'creationTimestamp', render: (v: string) => v ? new Date(v).toLocaleString() : null },
  ];

  const configMapColumns = [
    { title: 'Namespace', dataIndex: 'namespace', sorter: (a: ConfigMapRow, b: ConfigMapRow) => (a.namespace || '').localeCompare(b.namespace || '') },
    { title: 'Name', dataIndex: 'name', render: (v: string) => <Typography.Text code>{v}</Typography.Text> },
    { title: 'Keys', dataIndex: 'keys', width: 80 },
    { title: 'Bytes', dataIndex: 'bytes', width: 100, render: (n: number) => n > 1024 ? `${(n / 1024).toFixed(1)} KiB` : `${n} B` },
    { title: 'Age', dataIndex: 'creationTimestamp', render: (v: string) => v ? new Date(v).toLocaleString() : null },
  ];

  const ingressColumns = [
    { title: 'Namespace', dataIndex: 'namespace', sorter: (a: IngressRow, b: IngressRow) => (a.namespace || '').localeCompare(b.namespace || '') },
    { title: 'Name', dataIndex: 'name', render: (v: string) => <Typography.Text code>{v}</Typography.Text> },
    { title: 'Class', dataIndex: 'ingressClass', width: 100, render: (v: string) => v ? <Tag color="blue" style={{ margin: 0 }}>{v}</Tag> : null },
    {
      title: 'Hosts',
      dataIndex: 'hosts',
      render: (hs: string[]) => (hs || []).map(h => (
        <a key={h} href={`https://${h}`} target="_blank" rel="noreferrer" style={{ marginRight: 8 }}>{h}</a>
      )),
    },
    { title: 'TLS Secrets', dataIndex: 'tlsSecrets', width: 110, render: (n: number) => <Tag color={n > 0 ? 'green' : 'default'} style={{ margin: 0 }}>{n}</Tag> },
    { title: 'Address', dataIndex: 'address', render: (v: string) => v ? <Typography.Text code style={{ fontSize: 11 }}>{v}</Typography.Text> : null },
  ];

  const routeColumns = [
    { title: 'Namespace', dataIndex: 'namespace', sorter: (a: RouteRow, b: RouteRow) => (a.namespace || '').localeCompare(b.namespace || '') },
    { title: 'Name', dataIndex: 'name', render: (v: string) => <Typography.Text code>{v}</Typography.Text> },
    {
      title: 'URL',
      dataIndex: 'url',
      render: (v: string, row: RouteRow) => v
        ? <a href={v} target="_blank" rel="noreferrer">{v}</a>
        : (row.host ? <Typography.Text>{row.host}</Typography.Text> : <Typography.Text type="secondary">—</Typography.Text>),
    },
    { title: 'Service', dataIndex: 'service', width: 200, render: (v: string, row: RouteRow) => v ? <Typography.Text code style={{ fontSize: 11 }}>{v}{row.port != null ? `:${row.port}` : ''}</Typography.Text> : null },
    { title: 'TLS', dataIndex: 'tls', width: 100, render: (v: string) => v ? <Tag color="green" style={{ margin: 0 }}>{v}</Tag> : <Tag style={{ margin: 0 }}>none</Tag> },
    { title: 'Admitted', dataIndex: 'admitted', width: 100, render: (ok: boolean) => <Tag color={ok ? 'green' : 'red'} style={{ margin: 0 }}>{ok ? 'Yes' : 'No'}</Tag> },
  ];

  // Tab order is intentional: most-used (Pods, Deployments) first; networking
  // group (Services, Ingresses) next; supporting data (ConfigMaps, Events) after;
  // Namespaces last as a global drill-down. Keeps Ingresses in the visible
  // tab strip even on narrower screens — previously it was 6th and overflowed
  // into the antd "more" menu where operators didn't notice it.
  const tabItems = [
    {
      key: 'pods',
      label: <Space size={4}>Pods <Tag color="geekblue">{pods.length}</Tag></Space>,
        children: (
          <Table<KubePod>
            rowKey="name"
            size="small"
            loading={loadingPods}
            dataSource={pods}
            columns={podColumns as any}
            pagination={false}
            bordered={false}
            locale={{ emptyText: namespace ? 'No pods match the current namespace/selector.' : 'Select a namespace to view pods.' }}
          />
        )
    },
    {
      key: 'deployments',
      label: <Space size={4}>Deployments <Tag color="geekblue">{deployments.length}</Tag></Space>,
      children: (
        <Table<DeploymentRow>
          rowKey={(r) => `${r.namespace}/${r.name}`}
          size="small"
          loading={deploymentsLoading}
          dataSource={deployments}
          columns={deploymentColumns as any}
          pagination={{ pageSize: 25, size: 'small' }}
        />
      ),
    },
    {
      key: 'services',
      label: <Space size={4}>Services <Tag color="geekblue">{services.length}</Tag></Space>,
        children: (
          <Table<KubeService>
            rowKey="name"
            size="small"
            loading={loadingSvc}
            dataSource={services}
            columns={serviceColumns as any}
            pagination={false}
            bordered={false}
            locale={{ emptyText: namespace ? 'No services found for this namespace.' : 'Select a namespace to view services.' }}
          />
        )
    },
    {
      key: 'ingresses',
      label: <Space size={4}>Ingresses <Tag color="geekblue">{ingresses.length}</Tag></Space>,
      children: (
        <Table<IngressRow>
          rowKey={(r) => `${r.namespace}/${r.name}`}
          size="small"
          loading={ingressesLoading}
          dataSource={ingresses}
          columns={ingressColumns as any}
          pagination={{ pageSize: 25, size: 'small' }}
        />
      ),
    },
    ...(isOpenShift ? [{
      key: 'routes',
      label: <Space size={4}>Routes <Tag color="gold">{routes.length}</Tag></Space>,
      children: (
        <Table<RouteRow>
          rowKey={(r) => `${r.namespace}/${r.name}`}
          size="small"
          loading={routesLoading}
          dataSource={routes}
          columns={routeColumns as any}
          pagination={{ pageSize: 25, size: 'small' }}
        />
      ),
    }] : []),
    {
      key: 'configmaps',
      label: <Space size={4}>ConfigMaps <Tag color="geekblue">{configMaps.length}</Tag></Space>,
      children: (
        <Table<ConfigMapRow>
          rowKey={(r) => `${r.namespace}/${r.name}`}
          size="small"
          loading={configMapsLoading}
          dataSource={configMaps}
          columns={configMapColumns as any}
          pagination={{ pageSize: 25, size: 'small' }}
        />
      ),
    },
    {
      key: 'events',
      label: <Space size={4}>Events <Tag color="geekblue">{namespaceEvents.length}</Tag></Space>,
        children: (
          <Table<KubeEvent>
            rowKey={(row) => `${row.involvedName}-${row.lastTimestamp}-${row.reason}`}
            size="small"
            loading={namespaceEventsLoading}
            dataSource={namespaceEvents}
            pagination={false}
            bordered={false}
            locale={{ emptyText: namespace ? 'No events recorded for this namespace yet.' : 'Select a namespace to see events.' }}
            columns={[
            { title: 'Reason', dataIndex: 'reason' },
            { title: 'Type', dataIndex: 'type' },
            { title: 'Last', dataIndex: 'lastTimestamp' },
            { title: 'Object', render: (_: any, row) => `${row.involvedKind || ''} ${row.involvedName || ''}` },
            { title: 'Message', dataIndex: 'message' },
          ]}
        />
      )
    },
    {
      key: 'namespaces',
      label: 'Namespaces',
      children: (
        <Table<KubeNamespace>
          rowKey="name"
          size="small"
          dataSource={namespaces}
          columns={namespaceColumns as any}
          pagination={false}
          bordered={false}
        />
      )
    }
  ];

  return (
    <div className="page-shell">
      <Space style={{ marginBottom: 16 }}>
        <Typography.Title level={3} style={{ margin: 0 }}>Workloads</Typography.Title>
        <Select
          placeholder="Namespace"
          style={{ minWidth: 200 }}
          value={namespace}
          onChange={setNamespace}
          showSearch
          optionFilterProp="children"
        >
          {namespaces.map(ns => (
            <Option value={ns.name} key={ns.name}>{ns.name}</Option>
          ))}
        </Select>
      </Space>

      <Space style={{ marginBottom: 12 }} wrap>
        <Input
          style={{ minWidth: 260 }}
          placeholder="Label selector (e.g. app=trino,release=superset)"
          value={labelSelector}
          onChange={e => setLabelSelector(e.target.value)}
        />
        <Button onClick={() => setLabelSelector(labelSelector.trim())}>Apply filter</Button>
        <Button onClick={() => setLabelSelector('')}>Clear filter</Button>
        <Button onClick={refreshAll} icon={<ReloadOutlined />}>Refresh</Button>
      </Space>

      <Tabs
        activeKey={activeTab}
        onChange={setActiveTab}
        items={tabItems}
        type="card"
        size="small"
        tabBarGutter={4}
        tabBarExtraContent={
          <Space align="center" size="small">
            <Switch size="small" checked={autoRefreshWorkloads} onChange={setAutoRefreshWorkloads} />
            <span style={{ fontSize: 12 }}>Auto refresh</span>
            <Button onClick={refreshAll} size="small" icon={<ReloadOutlined />}>Refresh</Button>
          </Space>
        }
      />

      <Modal
        open={logsVisible}
        onCancel={() => setLogsVisible(false)}
        footer={null}
        width="80vw"
        title={(
          <Space>
            <span>{`Logs – ${logTitle}${logContainer ? ` [${logContainer}]` : ''}`}</span>
            {namespace && logPod && (
              <Select
                size="small"
                style={{ minWidth: 140 }}
                value={logContainer}
                onChange={(val) => {
                  setLogContainer(val);
                  void fetchLogs(logPod, val);
                }}
                placeholder="Container"
              >
                {logPod.containers?.map(c => (
                  <Select.Option key={c.name} value={c.name}>{c.name}</Select.Option>
                ))}
              </Select>
            )}
            <Tooltip title="Refresh logs">
              <Button
                size="small"
                icon={<ReloadOutlined />}
                onClick={() => logPod && fetchLogs(logPod, logContainer)}
                disabled={!logPod || logLoading}
              />
            </Tooltip>
            <Tooltip title="Download logs">
              <Button size="small" icon={<DownloadOutlined />} onClick={downloadLogs} disabled={!logContent || logLoading} />
            </Tooltip>
          </Space>
        )}
      >
        {logLoading ? <Spin /> : (
          <pre style={{ maxHeight: '70vh', overflow: 'auto', background: '#0d1117', color: '#c9d1d9', padding: 12, borderRadius: 6 }}>
            {logContent || 'No logs returned. The pod may be pending or restarting. Use Refresh to retry.'}
          </pre>
        )}
      </Modal>

      <Modal
        open={describeVisible}
        onCancel={() => setDescribeVisible(false)}
        footer={null}
        width="70vw"
        title={describeTitle}
      >
        {describeLoading ? <Spin /> : (
          <pre style={{ maxHeight: '70vh', overflow: 'auto', background: '#0d1117', color: '#c9d1d9', padding: 12, borderRadius: 6 }}>
            {describeContent || 'No data'}
          </pre>
        )}
      </Modal>

      <Modal
        open={podEventsVisible}
        onCancel={() => setPodEventsVisible(false)}
        footer={null}
        width="70vw"
        title={podEventsFor ? `Events – ${podEventsFor}` : 'Pod events'}
      >
        <Table<KubeEvent>
          rowKey={(row) => `${row.involvedName}-${row.lastTimestamp}-${row.reason}`}
          size="small"
          loading={podEventsLoading}
          dataSource={podEvents}
          pagination={false}
          columns={[
            { title: 'Reason', dataIndex: 'reason' },
            { title: 'Type', dataIndex: 'type' },
            { title: 'Last', dataIndex: 'lastTimestamp' },
            { title: 'Object', render: (_: any, row) => `${row.involvedKind || ''} ${row.involvedName || ''}` },
            { title: 'Message', dataIndex: 'message' },
          ]}
        />
      </Modal>
    </div>
  );
};

export default WorkloadsPage;
