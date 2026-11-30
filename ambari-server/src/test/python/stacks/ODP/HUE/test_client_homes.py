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
OLD = ("[[hdfs_clusters]]\n[[[default]]]\nhadoop_hdfs_home=/usr/odp/current/hadoop-hdfs\n[[yarn_clusters]]\n"
       "  [[[default]]]\n  hadoop_mapred_home=/usr/odp/current/hadoop-mapreduce/\n  [[[ha]]]\n  hadoop_mapred_home=/usr/odp/current/hadoop-mapreduce/\n")


def template():
  return [p for p in ET.parse(SERVICE / "configuration/hue-ini-template.xml").getroot().findall("property")
          if p.findtext("name") == "content"][0].findtext("value")


class TestHueClientHomes(unittest.TestCase):

  def test_old_templates_point_at_the_client_links(self):
    content = HUE_INI.with_client_homes(OLD)
    self.assertIn("hadoop_hdfs_home=/usr/odp/current/hadoop-hdfs-client\n", content)
    self.assertEqual(2, content.count("  hadoop_mapred_home=/usr/odp/current/hadoop-mapreduce-client\n"))
    self.assertEqual(content, HUE_INI.with_client_homes(content))

  def test_a_home_changed_by_hand_is_kept(self):
    manual = "hadoop_hdfs_home=/opt/hadoop\nhadoop_mapred_home=/opt/mapreduce\n"
    self.assertEqual(manual, HUE_INI.with_client_homes(manual))

  def test_the_stack_template_uses_the_client_links(self):
    content = template()
    self.assertEqual(content, HUE_INI.with_client_homes(content))
    self.assertNotRegex(content, r"/usr/odp/current/hadoop-(hdfs|mapreduce)/?\n")


if __name__ == "__main__":
  unittest.main()
