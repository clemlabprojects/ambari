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
import { CheckCircleFilled, CloseCircleFilled, LoadingOutlined } from '@ant-design/icons';
import type { ClusterProgress } from '../../pages/releasesAcrossClusters';

/**
 * What the Releases page is waiting for while it lists every cluster: one line per cluster with what it answered
 * (how many releases, or that it could not be read) or for how long it has been asked. Shown over the corner of the
 * table, see-through and without taking clicks, so the rows already listed stay usable; it goes away a few seconds
 * after the last cluster answered.
 */
const ClusterLoadProgress: React.FC<{ progress: ClusterProgress[] }> = ({ progress }) => {
  const loading = progress.some((p) => p.state === 'loading');
  const [now, setNow] = useState(() => Date.now());
  const [dismissed, setDismissed] = useState(false);

  useEffect(() => {
    setDismissed(false);
    if (loading) {
      const tick = setInterval(() => setNow(Date.now()), 500);
      return () => clearInterval(tick);
    }
    if (progress.length === 0) return undefined;
    const hide = setTimeout(() => setDismissed(true), 4000);
    return () => clearTimeout(hide);
  }, [loading, progress]);

  if (progress.length < 2 || dismissed) return null;
  const answered = progress.filter((p) => p.state !== 'loading').length;
  const seconds = (ms: number) => `${Math.max(0, Math.round(ms / 100) / 10).toFixed(1)} s`;

  return (
    <div role="status" aria-live="polite" data-testid="cluster-load-progress"
      style={{
        position: 'absolute', top: 8, right: 8, zIndex: 5, pointerEvents: 'none',
        minWidth: 230, maxWidth: 340, padding: '8px 12px', borderRadius: 8, fontSize: 12, lineHeight: '20px',
        background: 'rgba(20, 28, 48, 0.82)', color: '#f0f3fa', boxShadow: '0 4px 14px rgba(0, 0, 0, 0.25)',
      }}>
      <div style={{ fontWeight: 600, marginBottom: 2 }}>
        {loading ? `Reading clusters: ${answered} of ${progress.length} answered` : `${progress.length} clusters read`}
      </div>
      {progress.map((p) => (
        <div key={p.id} style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
          {p.state === 'loading' && <LoadingOutlined spin />}
          {p.state === 'done' && <CheckCircleFilled style={{ color: '#73d13d' }} />}
          {p.state === 'failed' && <CloseCircleFilled style={{ color: '#ff7875' }} />}
          <span style={{ flex: 1, minWidth: 0, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
            {p.name}
          </span>
          <span style={{ opacity: 0.85, fontVariantNumeric: 'tabular-nums', whiteSpace: 'nowrap' }}>
            {p.state === 'loading' && `waiting ${seconds(now - p.startedAt)}`}
            {p.state === 'done' && `${p.count} release${p.count === 1 ? '' : 's'} · ${seconds(p.ms ?? 0)}`}
            {p.state === 'failed' && `not reachable · ${seconds(p.ms ?? 0)}`}
          </span>
        </div>
      ))}
    </div>
  );
};

export default ClusterLoadProgress;
