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
import type React from 'react';
import { Tooltip } from 'antd';
import { QuestionCircleOutlined } from '@ant-design/icons';

/** A form field (or group): its `help` and `helpMore` are both shown behind an ⓘ next to its label. */
type WithHelp = { label?: string; help?: string; helpMore?: string };

/** The text behind a field's ⓘ: its help, then its details, each once. Empty when it has neither. */
export function helpText(field: WithHelp | undefined): string {
  const parts = [field?.help, field?.helpMore]
    .map(t => (typeof t === 'string' ? t.trim() : ''))
    .filter(Boolean);
  return Array.from(new Set(parts)).join('\n\n');
}

/**
 * What stays in view under a field, as a Form.Item `extra` (antd shows it below the field's errors, never in their
 * place): the given lines, one per row, blanks skipped; undefined when there is none.
 */
export function fieldNotes(...lines: (string | undefined)[]): React.ReactNode {
  const shown = lines.filter((l): l is string => typeof l === 'string' && l.trim() !== '');
  if (shown.length === 0) return undefined;
  if (shown.length === 1) return shown[0];
  return <>{shown.map((l, i) => <div key={i}>{l}</div>)}</>;
}

const tooltipText = (text: string) => <span style={{ whiteSpace: 'pre-line' }}>{text}</span>;
const TOOLTIP_STYLES = { root: { maxWidth: 440 } };
// Focus opens it too, so the ⓘ can be read from the keyboard.
const TRIGGER: ('hover' | 'focus')[] = ['hover', 'focus'];

/** The ⓘ itself: reachable with Tab, and clicking it toggles nothing (a checkbox's label, a collapse header). */
const icon = (label: string | undefined) => (
  <QuestionCircleOutlined
    role="img"
    tabIndex={0}
    aria-label={`More about ${label || 'this field'}`}
    onClick={(e) => { e.preventDefault(); e.stopPropagation(); }}
  />
);

/**
 * The `tooltip` of a Form.Item: the field's help behind an ⓘ next to its label, or nothing. antd strips the
 * tabIndex of the icon it is given, so the focusable icon is wrapped.
 */
export function moreHelpTooltip(field: WithHelp | undefined) {
  const text = helpText(field);
  return text
    ? { title: tooltipText(text), styles: TOOLTIP_STYLES, trigger: TRIGGER, icon: <span>{icon(field?.label)}</span> }
    : undefined;
}

/** The same ⓘ for a label the Form.Item does not render: a checkbox's, a group's. */
export function MoreHelpIcon({ field }: { field: WithHelp | undefined }) {
  const text = helpText(field);
  if (!text) return null;
  return (
    <Tooltip title={tooltipText(text)} styles={TOOLTIP_STYLES} trigger={TRIGGER}>
      <span style={{ marginLeft: 6, color: 'inherit', opacity: 0.65, cursor: 'help' }}>{icon(field?.label)}</span>
    </Tooltip>
  );
}
