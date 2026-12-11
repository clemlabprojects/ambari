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

package org.apache.ambari.server.serveraction.kerberos;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.apache.commons.lang.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * The Kerberos service names the KDPS add-ons installed on this Ambari server declare.
 * <p/>
 * A KDPS add-on is a folder {@code <KEY>/service.json} placed by a package under the add-on
 * directory. Its definition names the Kerberos accounts of a release in its {@code kerberos}
 * entries: {@code {"serviceName": "redis", "principalTemplate": "{{service}}-{{namespace}}@{{realm}}"}}.
 * Ambari issues the ad-hoc keytab of {@code <service>-<namespace>@REALM} for those names as it
 * does for the names listed in {@code kerberos.adhoc.keytab.headless.service.names}, so that
 * installing an add-on is enough to deploy it.
 * <p/>
 * A definition is read only under the conditions the KDPS view applies before it offers the
 * add-on: the directory, the add-on's folder and its {@code service.json} belong to root or to the
 * account running Ambari, only their owner may write them, and none is a symbolic link. Whoever
 * can place such a file can also edit {@code ambari.properties}, so an add-on widens nothing
 * beyond what that administrator may already allow. Every other rule of
 * {@link AdhocKeytabPrincipalPolicy} still applies to the principal.
 * <p/>
 * The folder is read again at every request: installing or removing an add-on needs no restart.
 */
final class AdhocKeytabAddonServices {

  private static final Logger LOG = LoggerFactory.getLogger(AdhocKeytabAddonServices.class);

  /** The folder name of an add-on: its service key, as the KDPS view requires it. */
  private static final Pattern ADDON_KEY = Pattern.compile("^[A-Z][A-Z0-9_-]*$");

  /**
   * A service name: lower case letters, digits and inner dashes. It starts a principal name, which
   * FreeIPA caps at 32 characters, and a dash and a namespace follow it.
   */
  private static final Pattern SERVICE_NAME = Pattern.compile("^[a-z0-9]([a-z0-9-]{0,28}[a-z0-9])?$");

  /** A definition larger than this is not one: the largest built into KDPS is a few hundred kilobytes. */
  private static final long MAX_DEFINITION_BYTES = 4L * 1024 * 1024;

  /** More folders than this are not read: the names of the first ones, in alphabetical order, count. */
  private static final int MAX_ADDONS = 256;

  private AdhocKeytabAddonServices() {
  }

  /**
   * The service names declared by the trusted add-ons of the directory.
   *
   * @param addonsDir the add-on directory, or blank when add-ons declare no service name
   * @return the names in lower case, never null; empty when the directory is missing or not trusted
   */
  static Set<String> serviceNames(String addonsDir) {
    if (StringUtils.isBlank(addonsDir)) {
      return Collections.emptySet();
    }
    Path root = Paths.get(addonsDir.trim());
    if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
      return Collections.emptySet();
    }
    String rootProblem = trustProblem(root);
    if (rootProblem != null) {
      LOG.warn("The KDPS add-on directory {} {}: the service names of its add-ons are not accepted in ad-hoc "
          + "keytab requests", root, rootProblem);
      return Collections.emptySet();
    }

    List<Path> folders = new ArrayList<>();
    try (Stream<Path> listed = Files.list(root)) {
      listed.sorted().limit(MAX_ADDONS).forEach(folders::add);
    } catch (IOException e) {
      LOG.warn("Cannot list the KDPS add-on directory {}: {}", root, e.toString());
      return Collections.emptySet();
    }

    Set<String> names = new TreeSet<>();
    for (Path folder : folders) {
      String key = folder.getFileName().toString();
      if (!ADDON_KEY.matcher(key).matches() || !Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) {
        continue;
      }
      Path definition = folder.resolve("service.json");
      if (!Files.isRegularFile(definition, LinkOption.NOFOLLOW_LINKS)) {
        continue;
      }
      String problem = trustProblem(folder);
      if (problem == null) {
        problem = trustProblem(definition);
      }
      if (problem != null) {
        LOG.warn("The definition of the KDPS add-on {} {}: its service names are not accepted in ad-hoc keytab "
            + "requests", key, problem);
        continue;
      }
      try {
        names.addAll(declaredNames(key, definition));
      } catch (IOException | RuntimeException e) {
        LOG.warn("Cannot read the definition of the KDPS add-on {}: {}", key, e.toString());
      }
    }
    return names;
  }

  /**
   * The {@code serviceName} of each entry of the definition's {@code kerberos} list.
   */
  private static Set<String> declaredNames(String key, Path definition) throws IOException {
    Set<String> names = new TreeSet<>();
    if (Files.size(definition) > MAX_DEFINITION_BYTES) {
      throw new IOException("it is larger than " + MAX_DEFINITION_BYTES + " bytes");
    }
    JsonElement parsed = new JsonParser().parse(new String(Files.readAllBytes(definition), StandardCharsets.UTF_8));
    if (!parsed.isJsonObject()) {
      return names;
    }
    JsonElement kerberos = ((JsonObject) parsed).get("kerberos");
    if (kerberos == null || !kerberos.isJsonArray()) {
      return names;
    }
    for (JsonElement entry : kerberos.getAsJsonArray()) {
      if (!entry.isJsonObject()) {
        continue;
      }
      JsonElement serviceName = entry.getAsJsonObject().get("serviceName");
      if (serviceName == null || !serviceName.isJsonPrimitive() || !serviceName.getAsJsonPrimitive().isString()) {
        continue;
      }
      String name = serviceName.getAsString().trim();
      if (name.isEmpty()) {
        continue;
      }
      if (SERVICE_NAME.matcher(name).matches()) {
        names.add(name);
      } else {
        LOG.warn("The KDPS add-on {} declares the Kerberos service name '{}', which is not made of lower case "
            + "letters, digits and inner dashes (30 characters at most): it is not accepted in ad-hoc keytab requests",
            key, name);
      }
    }
    return names;
  }

  /**
   * Why the file or folder is not trusted, or null when it is: it must belong to root or to the
   * account running Ambari, only its owner may write it, and it is not a symbolic link.
   */
  private static String trustProblem(Path path) {
    PosixFileAttributes attributes;
    try {
      attributes = Files.readAttributes(path, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    } catch (UnsupportedOperationException e) {
      return "is on a file system without owners and permissions, which Ambari cannot check";
    } catch (IOException e) {
      return "cannot be read (" + e.getMessage() + ")";
    }
    if (attributes.isSymbolicLink()) {
      return "is a symbolic link";
    }
    String owner = attributes.owner().getName();
    String self = System.getProperty("user.name");
    if (!"root".equals(owner) && !owner.equals(self)) {
      return "belongs to '" + owner + "', not to root or to the account running Ambari ('" + self + "')";
    }
    Set<PosixFilePermission> permissions = attributes.permissions();
    if (permissions.contains(PosixFilePermission.GROUP_WRITE) || permissions.contains(PosixFilePermission.OTHERS_WRITE)) {
      return "can be written by other accounts than its owner";
    }
    return null;
  }
}
