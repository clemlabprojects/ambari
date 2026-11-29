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

Ambari names the clusterHostInfo host lists after the components (<component name in lower case>_hosts):
a key the Ozone scripts or the Kerberos descriptor read for an Ozone component must name one, or the list
is always empty (ozone_om_hosts for OZONE_MANAGER, ozone_ozone_httpfs_gateway_hosts for the HttpFS gateway).
"""

from pathlib import Path
import re
import unittest
import xml.etree.ElementTree as ET

OZONE = Path(__file__).resolve().parents[5] / "main/resources/stacks/ODP/1.0/services/OZONE"
KEY = re.compile(r"""clusterHostInfo(?:/|'\]\s*\[\s*'|"\]\s*\[\s*")(ozone_[a-z0-9_]+)""")


def component_keys():
  root = ET.parse(str(OZONE / "metainfo.xml")).getroot()
  return {name.text.strip().lower() + "_hosts" for name in root.findall("./services/service/components/component/name")}


def keys_read():
  found = {}
  for path in sorted((OZONE / "package/scripts").glob("*.py")) + [OZONE / "kerberos.json"]:
    for key in KEY.findall(path.read_text()):
      found.setdefault(key, set()).add(path.name)
  return found


class TestClusterHostInfoKeys(unittest.TestCase):

  def test_the_component_names_are_found(self):
    self.assertIn("ozone_manager_hosts", component_keys())
    self.assertIn("ozone_httpfs_gateway_hosts", component_keys())

  def test_every_ozone_host_list_read_names_an_ozone_component(self):
    read = keys_read()
    self.assertIn("ozone_manager_hosts", read)
    unknown = {key: sorted(files) for key, files in read.items() if key not in component_keys()}
    self.assertEqual({}, unknown)


if __name__ == "__main__":
  unittest.main()
