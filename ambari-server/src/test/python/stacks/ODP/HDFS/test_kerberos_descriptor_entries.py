#!/usr/bin/env python3
"""
Licensed to the Apache Software Foundation (ASF) under one
or more contributor license agreements. See the NOTICE file
distributed with this work for additional information
regarding copyright ownership. The ASF licenses this file
to you under the Apache License, Version 2.0 (the
"License"); you may not use this file except in compliance
with the License. You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.

Ambari reads each entry of a Kerberos descriptor's "configurations" list as ONE configuration type
(KerberosConfigurationDescriptor keeps the first key of the entry): a second type in the same entry is
dropped without a word, and its settings never reach the cluster when Kerberos is enabled or a component
is added to a kerberized cluster. Every ODP descriptor must give each type its own entry.
"""

import json
from pathlib import Path
import unittest

SERVICES = Path(__file__).resolve().parents[5] / "main/resources/stacks/ODP/1.0/services"


def entries_with_several_types(node, where=""):
  """(place, types) of every configurations entry naming more than one configuration type."""
  found = []
  if isinstance(node, dict):
    for key, value in node.items():
      if key == "configurations" and isinstance(value, list):
        for entry in value:
          if isinstance(entry, dict) and len(entry) > 1:
            found.append((where, sorted(entry)))
      inner = where + "/" + node["name"] if "name" in node else where
      found.extend(entries_with_several_types(value, inner))
  elif isinstance(node, list):
    for item in node:
      found.extend(entries_with_several_types(item, where))
  return found


class TestKerberosDescriptorEntries(unittest.TestCase):

  def test_every_configurations_entry_names_one_type(self):
    descriptors = sorted(SERVICES.glob("*/kerberos.json"))
    self.assertTrue(descriptors, "no Kerberos descriptor found under " + str(SERVICES))
    for descriptor in descriptors:
      with self.subTest(service=descriptor.parent.name):
        found = entries_with_several_types(json.loads(descriptor.read_text()))
        self.assertEqual(found, [], "entries with several configuration types (all but the first are dropped)")

  def test_the_httpfs_gateways_get_kerberos_auth_types(self):
    # The settings that were dropped: both HttpFS gateways then used Hadoop's simple sign-in.
    for service, component, config_type in (("OZONE", "OZONE_HTTPFS_GATEWAY", "ozone-httpfs-site"),
                                            ("HDFS", "HTTPFS_GATEWAY", "httpfs-site")):
      descriptor = json.loads((SERVICES / service / "kerberos.json").read_text())
      comp = next(c for s in descriptor["services"] for c in s.get("components", []) if c["name"] == component)
      types = {}
      for entry in comp.get("configurations", []):
        first = next(iter(entry))
        types[first] = entry[first]
      self.assertEqual(types.get(config_type, {}).get("httpfs.authentication.type"), "kerberos", component)
      self.assertEqual(types.get(config_type, {}).get("httpfs.hadoop.authentication.type"), "kerberos", component)

  def test_the_ozone_manager_gets_kerberos_in_its_core_site(self):
    descriptor = json.loads((SERVICES / "OZONE" / "kerberos.json").read_text())
    comp = next(c for s in descriptor["services"] for c in s.get("components", []) if c["name"] == "OZONE_MANAGER")
    kept = {next(iter(entry)): entry[next(iter(entry))] for entry in comp.get("configurations", [])}
    self.assertEqual(kept.get("ozone-core-site", {}).get("hadoop.security.authentication"), "kerberos")


if __name__ == "__main__":
  unittest.main()
