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

/** The Releases page lists the releases of every cluster KDPS knows, unless the operator picks one. */
export const ALL_CLUSTERS = 'all';

/** How many releases are read from each cluster when all of them are listed (one request per cluster). */
export const RELEASES_PER_CLUSTER = 500;

/** A cluster as the Releases page lists it. */
export interface ListedCluster {
  id: string;
  name?: string;
  default?: boolean;
}

/** A release row; only the fields this module reads. */
export interface ClusterRelease {
  namespace: string;
  name: string;
  kubernetesCluster?: string;
}

/** A cluster whose releases could not be read, and why. */
export interface UnlistedCluster {
  id: string;
  name: string;
  error: string;
}

/**
 * The key of a release row: the same release name may be deployed in the same namespace of two clusters, so the
 * cluster is part of it. Releases of the default cluster keep their "<namespace>/<name>" key.
 */
export const releaseRowKey = (release: ClusterRelease): string => {
  const cluster = release.kubernetesCluster;
  const base = `${release.namespace}/${release.name}`;
  return !cluster || cluster === 'default' ? base : `${cluster}:${base}`;
};

/** Why a request failed, without the JSON envelope the server answers errors in ({"status":500,"message":...}). */
const reasonOf = (reason: any): string => {
  const text: string = reason?.message || String(reason);
  try {
    const body = JSON.parse(text);
    if (body && typeof body === 'object' && (body.message || body.error)) return String(body.message || body.error);
  } catch { /* not JSON: the message as it is */ }
  return text;
};

/**
 * Reads the releases of every cluster, in the clusters' order, each one tagged with its cluster. A cluster that
 * cannot be read does not hide the others: it is returned with the reason.
 *
 * @param clusters the clusters KDPS knows, the default one first
 * @param read     reads one cluster's releases ({@code undefined} names the default cluster)
 */
/** Where the listing of one cluster stands: asked, answered with so many releases, or not read. */
export interface ClusterProgress {
  id: string;
  name: string;
  state: 'loading' | 'done' | 'failed';
  /** When the cluster was asked, as Date.now(). */
  startedAt: number;
  /** How long it took to answer or to fail. */
  ms?: number;
  count?: number;
  error?: string;
}

/**
 * The releases of every cluster. Each cluster is asked at once and none waits for another: `onProgress` is called
 * when the clusters are asked and again each time one answers or fails, with where each cluster stands and the
 * releases read so far (in the order of the clusters), so a cluster that is slow or down does not hold back the
 * rows of the others.
 */
export async function listReleasesAcrossClusters<T extends ClusterRelease>(
  clusters: ListedCluster[],
  read: (cluster: string | undefined) => Promise<{ items?: T[] }>,
  onProgress?: (progress: ClusterProgress[], soFar: { items: T[]; unlisted: UnlistedCluster[] }) => void,
): Promise<{ items: T[]; unlisted: UnlistedCluster[] }> {
  const started = Date.now();
  const progress: ClusterProgress[] = clusters.map(c => ({
    id: c.id, name: c.name || c.id, state: 'loading', startedAt: started,
  }));
  const read_: Array<T[] | undefined> = clusters.map(() => undefined);
  const soFar = () => {
    const items: T[] = [];
    const unlisted: UnlistedCluster[] = [];
    clusters.forEach((cluster, i) => {
      if (progress[i].state === 'done') items.push(...(read_[i] || []));
      if (progress[i].state === 'failed') {
        unlisted.push({ id: cluster.id, name: cluster.name || cluster.id, error: progress[i].error || '' });
      }
    });
    return { items, unlisted };
  };
  const tell = () => { if (onProgress) onProgress(progress.map(p => ({ ...p })), soFar()); };
  tell();
  await Promise.all(clusters.map(async (cluster, i) => {
    try {
      const answer = await read(cluster.default ? undefined : cluster.id);
      read_[i] = (answer?.items || []).map(release => (
        { ...release, kubernetesCluster: release.kubernetesCluster || cluster.id }));
      progress[i] = { ...progress[i], state: 'done', ms: Date.now() - started, count: read_[i]!.length };
    } catch (reason) {
      progress[i] = { ...progress[i], state: 'failed', ms: Date.now() - started, error: reasonOf(reason) };
    }
    tell();
  }));
  return soFar();
}
