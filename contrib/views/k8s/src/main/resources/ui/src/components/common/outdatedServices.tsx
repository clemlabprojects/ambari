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
import { Button, Checkbox, Modal, Space, Typography } from 'antd';

/** One setting a deploy or an uninstall changes (secrets come hidden from the server). */
export type SettingChange = { configType: string; property: string; before?: string | null; after?: string | null };

/** A cluster service whose settings change, by the name Ambari shows (`label`) and its own (`service`). */
export type OutdatedService = { service: string; label: string; changes: SettingChange[] };

export const RESTART_TITLE = 'Automatically restart outdated services';

/** The services the operator left unticked: written, not restarted. */
export const declinedServices = (services: OutdatedService[], ticked: Set<string>): string[] =>
  services.map((s) => s.service).filter((s) => !ticked.has(s));

/** Below this window width each change is stacked (property, then before, then after) instead of in columns. */
export const NARROW_QUERY = '(max-width: 639px)';

/** The dialog follows the window: never wider than it, with a margin on each side. */
export const DIALOG_WIDTH = 'min(920px, calc(100vw - 32px))';

/** Where the changes start: in line with a service's label, past its checkbox. */
const LABEL_INDENT = 24;

/** A value of any length wraps anywhere, comma-separated lists and dotted names included. */
const wrapAnywhere: React.CSSProperties = { overflowWrap: 'anywhere', wordBreak: 'break-word', minWidth: 0 };

const mono: React.CSSProperties = {
  ...wrapAnywhere,
  fontFamily: 'ui-monospace, SFMono-Regular, Menlo, Consolas, "Liberation Mono", monospace',
  fontSize: 12,
};

const cell: React.CSSProperties = { ...mono, padding: '4px 8px', verticalAlign: 'top', textAlign: 'start' };

const headCell: React.CSSProperties = {
  padding: '4px 8px', textAlign: 'start', fontWeight: 600, fontSize: 12, borderBottom: '1px solid rgba(5, 5, 5, 0.06)',
};

/** Whether the window is narrow, following its resizes. */
const useNarrow = (): boolean => {
  const query = () => (typeof window !== 'undefined' && window.matchMedia ? window.matchMedia(NARROW_QUERY) : null);
  const [narrow, setNarrow] = React.useState<boolean>(() => !!query()?.matches);
  React.useEffect(() => {
    const q = query();
    if (!q) return undefined;
    const changed = () => setNarrow(q.matches);
    changed();
    q.addEventListener?.('change', changed);
    return () => q.removeEventListener?.('change', changed);
  }, []);
  return narrow;
};

/** A value as it reads in the dialog: monospace, wrapping anywhere; an empty one as "not set". */
const Value: React.FC<{ v?: string | null }> = ({ v }) => (v === null || v === undefined || v === ''
  ? <Typography.Text type="secondary" italic style={{ fontSize: 12 }}>not set</Typography.Text>
  : <span style={mono}>{v}</span>);

/** The changes of one service, by configuration type: a small heading, then its properties. */
export const ServiceChanges: React.FC<{ changes: SettingChange[]; narrow: boolean }> = ({ changes, narrow }) => {
  const byType = new Map<string, SettingChange[]>();
  changes.forEach((c) => byType.set(c.configType, [...(byType.get(c.configType) ?? []), c]));
  return (
    <div className="kdps-service-changes" style={{ marginInlineStart: LABEL_INDENT, marginTop: 4, minWidth: 0 }}>
      {[...byType.entries()].map(([type, list]) => (
        <section key={type} aria-label={type} style={{ marginBottom: 8, minWidth: 0 }}>
          <Typography.Text type="secondary" strong style={{ ...mono, display: 'block', marginBottom: 2 }}>
            {type}
          </Typography.Text>
          {narrow ? list.map((c) => (
            <dl key={c.property} className="kdps-change-stacked"
              style={{ margin: '0 0 8px', paddingInlineStart: 8, borderInlineStart: '2px solid rgba(5, 5, 5, 0.06)' }}>
              <dt style={{ ...mono, fontWeight: 600 }}>{c.property}</dt>
              <dd style={{ margin: 0 }}><Typography.Text type="secondary" style={{ fontSize: 12 }}>Before: </Typography.Text>
                <Value v={c.before} /></dd>
              <dd style={{ margin: 0 }}><Typography.Text type="secondary" style={{ fontSize: 12 }}>After: </Typography.Text>
                <Value v={c.after} /></dd>
            </dl>
          )) : (
            <table style={{ width: '100%', tableLayout: 'fixed', borderCollapse: 'collapse' }}>
              <colgroup>
                <col style={{ width: '30%' }} />
                <col style={{ width: '35%' }} />
                <col style={{ width: '35%' }} />
              </colgroup>
              <thead>
                <tr>
                  <th style={{ ...headCell, paddingInlineStart: 0 }}>Property</th>
                  <th style={headCell}>Before</th>
                  <th style={headCell}>After</th>
                </tr>
              </thead>
              <tbody>
                {list.map((c) => (
                  <tr key={c.property} style={{ borderBottom: '1px solid rgba(5, 5, 5, 0.06)' }}>
                    <td style={{ ...cell, paddingInlineStart: 0 }}>{c.property}</td>
                    <td style={cell}><Value v={c.before} /></td>
                    <td style={cell}><Value v={c.after} /></td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}
        </section>
      ))}
    </div>
  );
};

/** The list of the dialog: one checkbox per service, all ticked at first, select all, and each service's changes. */
export const OutdatedServicesChoice: React.FC<{
  services: OutdatedService[];
  onChange: (declined: string[]) => void;
}> = ({ services, onChange }) => {
  const [ticked, setTicked] = React.useState<Set<string>>(() => new Set(services.map((s) => s.service)));
  const [open, setOpen] = React.useState<Set<string>>(new Set());
  const narrow = useNarrow();
  const update = (next: Set<string>) => { setTicked(next); onChange(declinedServices(services, next)); };
  const all = ticked.size === services.length;
  return (
    <Space direction="vertical" style={{ width: '100%', minWidth: 0 }}>
      <Checkbox checked={all} indeterminate={ticked.size > 0 && !all}
        onChange={(e) => update(e.target.checked ? new Set(services.map((s) => s.service)) : new Set())}>
        Select all
      </Checkbox>
      {services.map((s) => (
        <div key={s.service} style={{ minWidth: 0 }}>
          <div className="kdps-service-line" style={{ display: 'flex', alignItems: 'center', flexWrap: 'nowrap', gap: 8, minWidth: 0 }}>
            <Checkbox checked={ticked.has(s.service)} aria-label={s.label} style={{ ...wrapAnywhere }} onChange={(e) => {
              const next = new Set(ticked);
              if (e.target.checked) next.add(s.service); else next.delete(s.service);
              update(next);
            }}>{s.label}</Checkbox>
            <Button size="small" type="link" style={{ flex: 'none', paddingInline: 0 }} onClick={() => setOpen((was) => {
              const next = new Set(was);
              if (next.has(s.service)) next.delete(s.service); else next.add(s.service);
              return next;
            })}>{open.has(s.service) ? 'Hide changes' : 'Show changes'}</Button>
          </div>
          {open.has(s.service) && <ServiceChanges changes={s.changes} narrow={narrow} />}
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
 * no service declined when nothing would be left outdated; to null when the operator cancels. The dialog stays inside
 * the window at any width: it follows the window's width, and its list scrolls inside it.
 */
export const askOutdatedServiceRestarts = (services: OutdatedService[] | undefined): Promise<string[] | null> => {
  if (!services || services.length === 0) return Promise.resolve([]);
  const choice = { declined: [] as string[] };
  return new Promise((resolve) => {
    Modal.confirm({
      title: RESTART_TITLE,
      width: DIALOG_WIDTH,
      centered: true,
      content: (
        <div className="kdps-outdated-services" style={{ maxHeight: 'calc(100vh - 200px)', overflowY: 'auto',
          overflowX: 'hidden', minWidth: 0 }}>
          <OutdatedServicesChoice services={services} onChange={(d) => { choice.declined = d; }} />
        </div>
      ),
      okText: 'Continue',
      cancelText: 'Cancel',
      onOk: () => resolve(choice.declined),
      onCancel: () => resolve(null),
    });
  });
};
