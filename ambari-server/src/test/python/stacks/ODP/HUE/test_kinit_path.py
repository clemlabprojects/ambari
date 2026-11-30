#!/usr/bin/env python3
"""
Licensed to the Apache Software Foundation (ASF) under one
or more contributor license agreements.  See the NOTICE file
distributed with this work for additional information
regarding copyright ownership.  The ASF licenses this file
to you under the Apache License, Version 2.0 (the
"License"); you may not use this file except in compliance
with the License.  You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
"""
import importlib.util
from pathlib import Path
import unittest
import xml.etree.ElementTree as ET


SERVICE = Path(__file__).resolve().parents[5] / "main/resources/stacks/ODP/1.2/services/HUE"


def load(name, path):
  spec = importlib.util.spec_from_file_location(name, path)
  module = importlib.util.module_from_spec(spec)
  spec.loader.exec_module(module)
  return module


HUE_INI = load("hue_ini", SERVICE / "package/scripts/hue_ini.py")
LINE = "kinit_path={{kinit_path_local}}"
# The [[kerberos]] section of templates installed before kinit_path was rendered
OLD_TEMPLATE = ("[desktop]\n{% if kerberos_enabled %}\n[[kerberos]]\nccache_path={{hue_kerberos_ccache_path}}\n"
                "hue_keytab={{hue_keytab}}\nhue_principal={{hue_principal}}\n{% endif %}\n"
                "{% if atlas_is_enabled %}\n[metadata]\n{% endif %}\n")


def template():
  return [p for p in ET.parse(SERVICE / "configuration/hue-ini-template.xml").getroot().findall("property")
          if p.findtext("name") == "content"][0].findtext("value")


class TestHueKinitPath(unittest.TestCase):

  def test_old_templates_get_kinit_path_in_the_kerberos_section(self):
    content = HUE_INI.with_kinit_path(OLD_TEMPLATE)
    kerberos = content.split("[[kerberos]]")[1].split("{% endif %}")[0]
    self.assertIn(LINE, kerberos)
    self.assertEqual(1, content.count(LINE))
    self.assertEqual(content, HUE_INI.with_kinit_path(content))

  def test_a_kinit_path_set_by_hand_is_kept(self):
    manual = OLD_TEMPLATE.replace("hue_principal={{hue_principal}}\n", "hue_principal={{hue_principal}}\nkinit_path=/opt/krb5/bin/kinit\n")
    self.assertEqual(manual, HUE_INI.with_kinit_path(manual))

  def test_a_template_without_kerberos_section_is_left_alone(self):
    plain = "[desktop]\nhttp_port=8888\n"
    self.assertEqual(plain, HUE_INI.with_kinit_path(plain))

  def test_the_stack_template_already_sets_kinit_path(self):
    content = template()
    self.assertIn(LINE, content.split("[[kerberos]]")[1].split("{% endif %}")[0])
    self.assertEqual(content, HUE_INI.with_kinit_path(content))


if __name__ == "__main__":
  unittest.main()
