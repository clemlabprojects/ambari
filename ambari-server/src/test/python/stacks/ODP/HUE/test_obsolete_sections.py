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

# The end of the templates installed before Hue 4: [proxy] with Hue's default whitelist, then [shell]
OLD_TAIL = """{% endif %}
[proxy]
whitelist=(localhost|127\\.0\\.0\\.1):(50030|50070|50060|50075)
[shell]
[[ shelltypes ]]
[[[ pig ]]]
nice_name="Pig Shell (Grunt)"
command="/usr/lib/pig/../../bin/pig -l /dev/null"
help="The command-line interpreter for Pig"
[[[[ environment ]]]]
[[[[[ JAVA_HOME ]]]]]
value="{{java_jdk}}"
[[[[[ HADOOP_CONF_DIR ]]]]]
value="/etc/hadoop/conf"
[[[ hbase ]]]
nice_name="HBase Shell"
command="/usr/{{stack_name}}/{{stack_version_formatted}}/hbase/bin/hbase shell"
help="The command-line HBase client interface."
[[[[ environment ]]]]
[[[[[ JAVA_HOME ]]]]]
value="{{java_jdk}}"
[[[[[ HADOOP_CONF_DIR ]]]]]
value="/etc/hadoop/conf"
[[[[[ HBASE_CONF_DIR ]]]]]
value="/etc/hbase/conf"

{% if has_zookeeper %}
[zookeeper]
{% endif %}
"""
NEW_TAIL = "{% endif %}\n{% if has_zookeeper %}\n[zookeeper]\n{% endif %}\n"


def template():
  return [p for p in ET.parse(SERVICE / "configuration/hue-ini-template.xml").getroot().findall("property")
          if p.findtext("name") == "content"][0].findtext("value")


class TestHueObsoleteSections(unittest.TestCase):

  def test_old_templates_lose_the_shell_and_default_proxy_sections(self):
    self.assertEqual(NEW_TAIL, HUE_INI.without_obsolete_sections(OLD_TAIL))

  def test_a_proxy_whitelist_changed_by_hand_is_kept(self):
    custom = OLD_TAIL.replace("(50030|50070|50060|50075)", "(9870|8088)")
    content = HUE_INI.without_obsolete_sections(custom)
    self.assertIn("[proxy]\nwhitelist=(localhost|127\\.0\\.0\\.1):(9870|8088)\n", content)
    self.assertNotIn("[shell]", content)

  def test_a_shell_section_at_the_end_is_removed(self):
    self.assertEqual("[useradmin]\n", HUE_INI.without_obsolete_sections("[useradmin]\n[shell]\n[[ shelltypes ]]\n"))

  def test_the_stack_template_has_neither_section(self):
    content = template()
    self.assertNotIn("[shell]", content)
    self.assertNotIn("[proxy]", content)
    self.assertEqual(content, HUE_INI.without_obsolete_sections(content))


if __name__ == "__main__":
  unittest.main()
