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
import sys
import types
import unittest
from unittest import mock


SCRIPTS = Path(__file__).resolve().parents[5] / "main/resources/stacks/ODP/1.3/services/IMPALA/package/scripts"


def load_impala_base():
  # setup_ranger_impala pulls the whole Ranger plugin machinery; the link selection does not use it
  sys.modules.setdefault("setup_ranger_impala", types.SimpleNamespace(setup_ranger_impala=None))
  spec = importlib.util.spec_from_file_location("impala_base_under_test", SCRIPTS / "impala_base.py")
  module = importlib.util.module_from_spec(spec)
  spec.loader.exec_module(module)
  return module


IMPALA_BASE = load_impala_base()
EDGE, WORKER, MASTER = "edge11.example.com", "worker13.example.com", "master11.example.com"


def moved_links(host, current_host_name):
  """The links select_impala_packages moves on host, for a cluster with the catalog and the statestore on EDGE,
  the daemon on WORKER and clients everywhere. current_host_name is what params resolves for that host."""
  params = types.SimpleNamespace(
    hostname=host, socket_host_name=host, current_host_name=current_host_name, stack_root="/usr/odp",
    impala_daemon_hosts=[WORKER], impala_catalog_hosts=[EDGE], impala_state_store_hosts=[EDGE],
    impala_client_hosts=[EDGE, MASTER, WORKER])
  with mock.patch.dict(sys.modules, {"params": params}), \
       mock.patch.object(IMPALA_BASE.stack_select, "select_packages"), \
       mock.patch.object(IMPALA_BASE.stack_select, "select") as select, \
       mock.patch.object(IMPALA_BASE, "Logger"), \
       mock.patch.object(IMPALA_BASE.os.path, "lexists", return_value=True):
    IMPALA_BASE.select_impala_packages("1.3.2.0-82")
  return sorted(call.args[0] for call in select.call_args_list)


class TestImpalaLinks(unittest.TestCase):

  def test_a_client_only_host_moves_every_component_link(self):
    # params falls back to the first Impala host (EDGE) as current_host_name on a host running no Impala process
    self.assertEqual(["impala-catalog-service", "impala-daemon", "impala-state-store"], moved_links(MASTER, EDGE))

  def test_the_catalog_and_statestore_host_moves_the_daemon_link(self):
    self.assertEqual(["impala-daemon"], moved_links(EDGE, EDGE))

  def test_the_daemon_host_moves_the_catalog_and_statestore_links(self):
    self.assertEqual(["impala-catalog-service", "impala-state-store"], moved_links(WORKER, WORKER))

  def test_short_host_names_match(self):
    self.assertEqual(["impala-daemon"], moved_links("edge11", EDGE))


if __name__ == "__main__":
  unittest.main()
