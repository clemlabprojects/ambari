/*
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

package org.apache.ambari.view.k8s.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.ambari.view.k8s.model.FormField;
import org.apache.ambari.view.k8s.model.stack.StackServiceDef;

/**
 * The options of a service form recorded with the release ({@link FormField#recordWithRelease}), one mechanism for
 * all of them. A deploy that carries the service form (an install, Upgrade/Config) decides each option as sent, a
 * field left out being unticked, and that choice is recorded in the release's ledger once the deploy is planned. A
 * redeploy that carries no form (Resync / restart, Refresh security profile, autoscaling, a GitOps catalog save) puts
 * the recorded choice back into its form values before anything reads them, so every step sees the option as the
 * operator left it and none undoes it. A release with nothing recorded (deployed before the option existed) is left
 * as it was: the option is off, its default.
 */
final class RecordedOptions {

    private RecordedOptions() {
    }

    /** The form paths of the definition's options recorded with the release, in form order. */
    static List<String> paths(StackServiceDef def) {
        List<String> out = new ArrayList<>();
        if (def != null && def.form != null) walk(def.form, out);
        return out;
    }

    /** The definition's fields, groups included, that declare {@link FormField#configurationRightWhen}. */
    static List<FormField> fieldsNeedingConfigurationRight(StackServiceDef def) {
        List<FormField> out = new ArrayList<>();
        if (def != null && def.form != null) collectConfigurationRight(def.form, out);
        return out;
    }

    /** The label of the definition's field at {@code path}, or the path when it has none. */
    static String label(StackServiceDef def, String path) {
        FormField f = def == null || def.form == null ? null : find(def.form, path);
        return f == null || f.label == null || f.label.isBlank() ? path : f.label;
    }

    private static FormField find(List<FormField> fields, String path) {
        for (FormField f : fields) {
            if (f == null) continue;
            if (path.equals(f.name)) return f;
            if (f.fields != null) {
                FormField inner = find(f.fields, path);
                if (inner != null) return inner;
            }
        }
        return null;
    }

    private static void walk(List<FormField> fields, List<String> out) {
        for (FormField f : fields) {
            if (f == null) continue;
            if (f.fields != null) walk(f.fields, out);
            if (f.recordWithRelease && f.name != null && !f.name.isBlank() && !out.contains(f.name)) out.add(f.name);
        }
    }

    private static void collectConfigurationRight(List<FormField> fields, List<FormField> out) {
        for (FormField f : fields) {
            if (f == null) continue;
            if (f.fields != null) collectConfigurationRight(f.fields, out);
            if (f.configurationRightWhen != null && !f.configurationRightWhen.isBlank()) out.add(f);
        }
    }

    /**
     * Decides the recorded options of a deploy and, for a deploy without the form, puts the recorded ones that are
     * ticked into its form values.
     *
     * @param paths    the options ({@link #paths})
     * @param form     the deploy's form values, changed in place when the deploy carries no form
     * @param fromForm whether the deploy carries the service form
     * @param recorded what the release records ({@code ProvisioningLedger#options})
     * @return the choice of each option this deploy makes, to record once it is planned: every option for a deploy
     *         with the form; for one without, only those the release records (nothing new is recorded)
     */
    static Map<String, Boolean> apply(List<String> paths, Map<String, Object> form, boolean fromForm,
                                      Map<String, Boolean> recorded) {
        Map<String, Boolean> decided = new LinkedHashMap<>();
        for (String path : paths) {
            if (fromForm) {
                decided.put(path, ticked(form, path));
            } else {
                Boolean kept = recorded == null ? null : recorded.get(path);
                if (kept == null) continue;
                decided.put(path, kept);
                if (kept) put(form, path, Boolean.TRUE);
            }
        }
        return decided;
    }

    /**
     * Whether an option is ticked in the form values: the one reading of an option that the configuration right check,
     * the record and the step acting on it all use, so that no request can be read one way by the check and another
     * way by the grant (e.g. a flat {@code "a.b": false} beside a nested {@code {"a": {"b": true}}}: the flat key wins
     * everywhere, as for the platform grants' gates).
     */
    static boolean ticked(Map<String, Object> form, String path) {
        return truthy(valueAt(form, path));
    }

    static boolean truthy(Object v) {
        return v != null && "true".equalsIgnoreCase(String.valueOf(v).trim());
    }

    /** The form value at a dotted path, flat key first. */
    @SuppressWarnings("unchecked")
    static Object valueAt(Map<String, Object> values, String path) {
        if (values == null || path == null) return null;
        if (values.containsKey(path)) return values.get(path);
        Object cur = values;
        for (String part : path.split("\\.")) {
            if (!(cur instanceof Map<?, ?> m)) return null;
            cur = ((Map<String, Object>) m).get(part);
        }
        return cur;
    }

    /** Puts a value at a dotted path of the form, copying the maps on the way (they may not be changeable). */
    @SuppressWarnings("unchecked")
    static void put(Map<String, Object> form, String path, Object value) {
        String[] parts = path.split("\\.");
        Map<String, Object> cur = form;
        for (int i = 0; i < parts.length - 1; i++) {
            Object next = cur.get(parts[i]);
            Map<String, Object> copy = next instanceof Map<?, ?> m ? new LinkedHashMap<>((Map<String, Object>) m)
                    : new LinkedHashMap<>();
            cur.put(parts[i], copy);
            cur = copy;
        }
        cur.put(parts[parts.length - 1], value);
    }
}
