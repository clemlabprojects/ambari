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
import { Button, Checkbox, Modal, Space, Table, Typography } from 'antd';

/** One setting a deploy or an uninstall changes (secrets come hidden from the server). */
export type SettingChange = { configType: string; property: string; before?: string | null; after?: string | null };

/** A cluster service whose settings change, by the name Ambari shows (`label`) and its own (`service`). */
export type OutdatedService = { service: string; label: string; changes: SettingChange[] };

export const RESTART_TITLE = 'Automatically restart outdated services';

/** The services the operator left unticked: written, not restarted. */
export const declinedServices = (services: OutdatedService[], ticked: Set<string>): string[] =>
  services.map((s) => s.service).filter((s) => !ticked.has(s));

const shown = (v?: string | null) => (v === null || v === undefined || v === '' ? '(not set)' : v);

/** The list of the dialog: one checkbox per service, all ticked at first, select all, and each service's changes. */
export const OutdatedServicesChoice: React.FC<{
  services: OutdatedService[];
  onChange: (declined: string[]) => void;
}> = ({ services, onChange }) => {
  const [ticked, setTicked] = React.useState<Set<string>>(() => new Set(services.map((s) => s.service)));
  const [open, setOpen] = React.useState<Set<string>>(new Set());
  const update = (next: Set<string>) => { setTicked(next); onChange(declinedServices(services, next)); };
  const all = ticked.size === services.length;
  return (
    <Space direction="vertical" style={{ width: '100%' }}>
      <Checkbox checked={all} indeterminate={ticked.size > 0 && !all}
        onChange={(e) => update(e.target.checked ? new Set(services.map((s) => s.service)) : new Set())}>
        Select all
      </Checkbox>
      {services.map((s) => (
        <div key={s.service}>
          <Space>
            <Checkbox checked={ticked.has(s.service)} aria-label={s.label} onChange={(e) => {
              const next = new Set(ticked);
              if (e.target.checked) next.add(s.service); else next.delete(s.service);
              update(next);
            }}>{s.label}</Checkbox>
            <Button size="small" type="link" onClick={() => {
              const next = new Set(open);
              if (next.has(s.service)) next.delete(s.service); else next.add(s.service);
              setOpen(next);
            }}>{open.has(s.service) ? 'Hide changes' : 'Show changes'}</Button>
          </Space>
          {open.has(s.service) && (
            <Table size="small" pagination={false} rowKey={(c) => `${c.configType}/${c.property}`}
              dataSource={s.changes} style={{ marginTop: 4 }}
              columns={[
                { title: 'Settings', dataIndex: 'configType', key: 'type' },
                { title: 'Property', dataIndex: 'property', key: 'property' },
                { title: 'Before', key: 'before', render: (_: unknown, c: SettingChange) => shown(c.before) },
                { title: 'After', key: 'after', render: (_: unknown, c: SettingChange) => shown(c.after) },
              ]} />
          )}
        </div>
      ))}
      <Typography.Text type="secondary">
        A ticked service has all its components that wait for a restart restarted, also for changes made earlier by
        others. An unticked service gets its new settings without a restart; Ambari shows it as needing one.
      </Typography.Text>
    </Space>
  );
};

/**
 * Asks which outdated services KDPS restarts, before an operation that changes their settings. Resolves at once to
 * no service declined when nothing would be left outdated; to null when the operator cancels.
 */
export const askOutdatedServiceRestarts = (services: OutdatedService[] | undefined): Promise<string[] | null> => {
  if (!services || services.length === 0) return Promise.resolve([]);
  const choice = { declined: [] as string[] };
  return new Promise((resolve) => {
    Modal.confirm({
      title: RESTART_TITLE,
      width: 760,
      content: <OutdatedServicesChoice services={services} onChange={(d) => { choice.declined = d; }} />,
      okText: 'Continue',
      cancelText: 'Cancel',
      onOk: () => resolve(choice.declined),
      onCancel: () => resolve(null),
    });
  });
};
