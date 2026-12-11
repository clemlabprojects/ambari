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

package org.apache.ambari.view.k8s.service.grants;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

/**
 * A storage location of the platform (a Hive warehouse), as the Ranger policies that let an account read and write
 * under it and nothing more: on HDFS, the path and what is below it; on Ozone, read on the volume and the bucket (Ozone
 * checks them before a key) and the keys under the location's prefix. "Like the hive user" on its warehouse, without
 * the rights to change ACLs or to create or delete volumes and buckets.
 *
 * <p>Accesses: HDFS read, write, execute (read: read, execute); Ozone volume read, list; bucket read, list; keys read,
 * write, create, list, delete (read: read, list).
 *
 * @param type    {@code hdfs} or {@code ozone}; null when KDPS cannot grant on it ({@link #problem})
 * @param path    the HDFS path, or the key prefix in the Ozone bucket (empty for the whole bucket)
 * @param volume  the Ozone volume
 * @param bucket  the Ozone bucket
 * @param problem why KDPS gives no rights there, or null
 */
public record StorageLocation(String type, String path, String volume, String bucket, String problem) {

    private static final Pattern OZONE_NAME = Pattern.compile("[a-z0-9][a-z0-9.-]{2,62}");

    private static StorageLocation refused(String why) {
        return new StorageLocation(null, null, null, null, why);
    }

    /**
     * Reads a location: {@code /path} or {@code hdfs://authority/path} (HDFS), {@code ofs://service/volume/bucket/prefix}
     * or {@code o3fs://bucket.volume.service/prefix} (Ozone). Anything else, the root, a path with fewer than two
     * directories, a wildcard or {@code ..} is refused with the reason.
     */
    public static StorageLocation parse(String uri) {
        String u = uri == null ? "" : uri.trim();
        if (u.contains("..") || u.contains("*") || u.contains("?") || u.contains("{") || u.contains(" ")) {
            return refused("it holds a wildcard, a space or '..'");
        }
        String scheme = "";
        String rest = u;
        int sep = u.indexOf("://");
        if (sep > 0) {
            scheme = u.substring(0, sep).toLowerCase();
            rest = u.substring(sep + 3);
        }
        switch (scheme) {
            case "", "hdfs", "viewfs" -> {
                String path = scheme.isEmpty() ? rest : (rest.indexOf('/') < 0 ? "/" : rest.substring(rest.indexOf('/')));
                path = trimSlashes(path);
                if (path.isEmpty() || !u.startsWith("/") && scheme.isEmpty()) {
                    return refused("it is not an absolute path");
                }
                if (path.split("/").length < 2) return refused("it is too close to the root to grant");
                return new StorageLocation("hdfs", "/" + path, null, null, null);
            }
            case "ofs" -> {
                String[] parts = trimSlashes(rest).split("/", 4);
                if (parts.length < 3) return refused("it names no volume and bucket");
                return ozone(parts[1], parts[2], parts.length > 3 ? parts[3] : "");
            }
            case "o3fs" -> {
                int slash = rest.indexOf('/');
                String authority = slash < 0 ? rest : rest.substring(0, slash);
                String[] names = authority.split("\\.");
                if (names.length < 2) return refused("it names no bucket and volume");
                return ozone(names[1], names[0], slash < 0 ? "" : rest.substring(slash + 1));
            }
            default -> {
                return refused("it is reached through " + scheme + "://, where KDPS gives no Ranger rights");
            }
        }
    }

    private static StorageLocation ozone(String volume, String bucket, String prefix) {
        if (!OZONE_NAME.matcher(volume).matches() || !OZONE_NAME.matcher(bucket).matches()) {
            return refused("its volume or bucket is not an Ozone name");
        }
        return new StorageLocation("ozone", trimSlashes(prefix), volume, bucket, null);
    }

    private static String trimSlashes(String s) {
        return s.replaceAll("^/+", "").replaceAll("/+$", "").replaceAll("/{2,}", "/");
    }

    /**
     * The KDPS storage policies of the location for {@code account}: named after the location and the resource level
     * only ({@code kdps:storage/hdfs rw: /path}, {@code kdps:storage/ozone volume: v}, {@code ... bucket: v/b},
     * {@code ... keys rw: v/b/prefix}), so that every release reading the same location, in any namespace or KDPS
     * cluster, shares them and adds its own account; described by the location too, ending with
     * {@code (KDPS storage)}. Equal levels of two locations merge.
     */
    public List<JsonObject> policies(String account, boolean write) {
        String mode = write ? "rw" : "ro";
        String how = write ? "Read and write" : "Read";
        List<JsonObject> out = new ArrayList<>();
        if ("hdfs".equals(type)) {
            JsonObject resources = new JsonObject();
            resources.add("path", values(true, path));
            out.add(policy(StoragePolicies.NAME_PREFIX + "hdfs " + mode + ": " + path,
                    how + " under hdfs " + path, resources, account,
                    write ? List.of("read", "write", "execute") : List.of("read", "execute")));
            return out;
        }
        JsonObject vol = new JsonObject();
        vol.add("volume", values(false, volume));
        out.add(policy(StoragePolicies.NAME_PREFIX + "ozone volume: " + volume, "Reach the ozone volume " + volume,
                vol, account, List.of("read", "list")));
        JsonObject bkt = new JsonObject();
        bkt.add("volume", values(false, volume));
        bkt.add("bucket", values(false, bucket));
        out.add(policy(StoragePolicies.NAME_PREFIX + "ozone bucket: " + volume + "/" + bucket,
                "Reach the ozone bucket " + volume + "/" + bucket, bkt, account, List.of("read", "list")));
        JsonObject keys = new JsonObject();
        keys.add("volume", values(false, volume));
        keys.add("bucket", values(false, bucket));
        keys.add("key", path.isEmpty() ? values(false, "*") : values(false, path, path + "/*"));
        String where = volume + "/" + bucket + "/" + (path.isEmpty() ? "*" : path);
        out.add(policy(StoragePolicies.NAME_PREFIX + "ozone keys " + mode + ": " + where, how + " under ozone " + where,
                keys, account, write ? List.of("read", "write", "create", "list", "delete") : List.of("read", "list")));
        return out;
    }

    private static JsonObject values(boolean recursive, String... values) {
        JsonObject r = new JsonObject();
        JsonArray a = new JsonArray();
        for (String v : values) a.add(v);
        r.add("values", a);
        r.addProperty("isExcludes", false);
        r.addProperty("isRecursive", recursive);
        return r;
    }

    private static JsonObject policy(String name, String description, JsonObject resources, String account,
                                     List<String> accesses) {
        JsonObject p = new JsonObject();
        p.addProperty("name", name);
        p.addProperty("description", description + " " + StoragePolicies.MARKER);
        p.add("resources", resources);
        JsonObject item = new JsonObject();
        JsonArray users = new JsonArray();
        users.add(account);
        item.add("users", users);
        item.add("groups", new JsonArray());
        JsonArray a = new JsonArray();
        for (String access : accesses) {
            JsonObject o = new JsonObject();
            o.addProperty("type", access);
            o.addProperty("isAllowed", true);
            a.add(o);
        }
        item.add("accesses", a);
        item.addProperty("delegateAdmin", false);
        JsonArray items = new JsonArray();
        items.add(item);
        p.add("policyItems", items);
        return p;
    }

}
