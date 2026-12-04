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
import { listReleasesAcrossClusters, releaseRowKey } from '../releasesAcrossClusters';

const clusters = [
  { id: 'default', name: 'Default cluster', default: true },
  { id: 'crc2', name: 'CRC second' },
  { id: 'k8s21', name: 'dev21 Kubernetes' },
];

describe('releases across clusters', () => {
  it('lists the releases of every cluster, each with its cluster, in the clusters\' order', async () => {
    const asked: (string | undefined)[] = [];
    const { items, unlisted } = await listReleasesAcrossClusters(clusters, async (cluster) => {
      asked.push(cluster);
      return { items: [{ namespace: 'trino', name: `t-${cluster ?? 'default'}`, kubernetesCluster: undefined as string | undefined }] };
    });
    expect(asked).toEqual([undefined, 'crc2', 'k8s21']);
    expect(items.map(r => [r.name, r.kubernetesCluster])).toEqual([
      ['t-default', 'default'], ['t-crc2', 'crc2'], ['t-k8s21', 'k8s21'],
    ]);
    expect(unlisted).toEqual([]);
  });

  it('keeps the cluster the server names, and lists the others when one cannot be read', async () => {
    const { items, unlisted } = await listReleasesAcrossClusters(clusters, async (cluster) => {
      if (cluster === 'k8s21') throw new Error('{ "status": 500, "message": "Cluster API is unreachable" }');
      return { items: [{ namespace: 'bi', name: 'superset', kubernetesCluster: cluster ?? 'default' }] };
    });
    expect(items).toHaveLength(2);
    expect(unlisted).toEqual([{ id: 'k8s21', name: 'dev21 Kubernetes', error: 'Cluster API is unreachable' }]);
  });

  it('keys a row by its cluster, so one release name in two clusters makes two rows', () => {
    expect(releaseRowKey({ namespace: 'trino', name: 't1', kubernetesCluster: 'default' })).toBe('trino/t1');
    expect(releaseRowKey({ namespace: 'trino', name: 't1' })).toBe('trino/t1');
    expect(releaseRowKey({ namespace: 'trino', name: 't1', kubernetesCluster: 'crc2' })).toBe('crc2:trino/t1');
  });
});

describe('listing every cluster without waiting for the slowest', () => {
  const clusters = [{ id: 'default', name: 'Default cluster', default: true }, { id: 'crc2', name: 'CRC second' },
    { id: 'k8s21', name: 'k8s21' }];

  it('tells where each cluster stands and hands over the rows as they arrive', async () => {
    const release: Record<string, () => void> = {};
    const fail: Record<string, (e: Error) => void> = {};
    const seen: Array<{ states: string[]; rows: string[]; unlisted: string[] }> = [];
    const done = listReleasesAcrossClusters(clusters,
      (cluster) => new Promise<{ items: any[] }>((resolve, reject) => {
        const id = cluster ?? 'default';
        release[id] = () => resolve({ items: [{ namespace: 'ns', name: `rel-${id}` }] });
        fail[id] = reject;
      }),
      (progress, soFar) => seen.push({
        states: progress.map(p => `${p.id}:${p.state}`),
        rows: soFar.items.map(r => `${r.kubernetesCluster}/${r.name}`),
        unlisted: soFar.unlisted.map(u => u.id),
      }));

    await Promise.resolve();
    expect(seen[0]).toEqual({ states: ['default:loading', 'crc2:loading', 'k8s21:loading'], rows: [], unlisted: [] });

    release.crc2();
    await new Promise(r => setTimeout(r, 0));
    expect(seen[seen.length - 1]).toEqual({
      states: ['default:loading', 'crc2:done', 'k8s21:loading'], rows: ['crc2/rel-crc2'], unlisted: [] });

    release.default();
    await new Promise(r => setTimeout(r, 0));
    // In the order of the clusters, whatever the order they answered in.
    expect(seen[seen.length - 1].rows).toEqual(['default/rel-default', 'crc2/rel-crc2']);

    fail.k8s21(new Error('{"status":500,"message":"Request failed."}'));
    const result = await done;
    expect(seen[seen.length - 1].states).toEqual(['default:done', 'crc2:done', 'k8s21:failed']);
    expect(result.items.map(r => r.name)).toEqual(['rel-default', 'rel-crc2']);
    expect(result.unlisted).toEqual([{ id: 'k8s21', name: 'k8s21', error: 'Request failed.' }]);
  });

  it('counts the releases of each cluster and how long it took', async () => {
    let last: any[] = [];
    await listReleasesAcrossClusters(clusters.slice(0, 2),
      async (cluster) => ({ items: cluster ? [] : [{ namespace: 'a', name: 'x' }, { namespace: 'a', name: 'y' }] }),
      (progress) => { last = progress; });

    expect(last.map(p => [p.id, p.state, p.count])).toEqual([['default', 'done', 2], ['crc2', 'done', 0]]);
    expect(last.every(p => typeof p.ms === 'number')).toBe(true);
  });
});

