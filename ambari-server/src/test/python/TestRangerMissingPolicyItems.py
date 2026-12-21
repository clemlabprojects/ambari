#!/usr/bin/env python3
'''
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
'''
import json
import threading
from http.server import BaseHTTPRequestHandler, HTTPServer
from unittest import TestCase

from resource_management.core.logger import Logger
from resource_management.libraries.functions.ranger_functions_v2 import RangeradminV2, missing_policy_items

ALL = ["describe_configs", "alter_configs", "idempotent_write", "create", "configure", "describe", "kafka_admin", "cluster_action", "alter"]


def item(users, accesses, groups=None):
  out = {"accesses": [{"type": a, "isAllowed": True} for a in accesses], "users": users, "delegateAdmin": False}
  if groups is not None:
    out["groups"] = groups
  return out


class TestRangerMissingPolicyItems(TestCase):
  """A policy that already exists gets what it lacks, and loses nothing (AMBARI-1328)."""

  def setUp(self):
    Logger.initialize_logger()

  def test_an_account_the_policy_does_not_name_gets_its_item(self):
    # The policy an install before the fix created: hive and atlas only.
    existing = [item(["hive", "atlas"], ALL)]
    wanted = [item(["hive", "atlas"], ALL), item(["hbase", "impala"], ["idempotent_write"])]
    self.assertEqual(missing_policy_items(existing, wanted),
                     [{"accesses": [{"type": "idempotent_write", "isAllowed": True}], "users": ["hbase", "impala"], "delegateAdmin": False}])

  def test_a_policy_that_lacks_nothing_is_left_alone(self):
    existing = [item(["hive", "atlas"], ALL), item(["hbase"], ["idempotent_write"])]
    wanted = [item(["hive", "atlas"], ALL), item(["hbase"], ["idempotent_write"])]
    self.assertEqual(missing_policy_items(existing, wanted), [])
    # Rights an operator added, or gave another way round, count: nothing is asked twice.
    wider = [item(["hbase", "hive", "atlas"], ALL)]
    self.assertEqual(missing_policy_items(wider, wanted), [])
    split = [item(["hive"], ALL[:4]), item(["hive", "atlas"], ALL[4:]), item(["atlas"], ALL[:4]), item(["hbase"], ["idempotent_write", "describe"])]
    self.assertEqual(missing_policy_items(split, wanted), [])

  def test_only_the_rights_lacking_are_added_and_a_denied_one_does_not_count(self):
    existing = [item(["atlas"], ["describe", "create"]),
                {"accesses": [{"type": "idempotent_write", "isAllowed": False}], "users": ["hbase"], "delegateAdmin": False}]
    wanted = [item(["atlas"], ["describe", "create", "alter"]), item(["hbase", "nifi"], ["idempotent_write"])]
    self.assertEqual(missing_policy_items(existing, wanted), [
      {"accesses": [{"type": "alter", "isAllowed": True}], "users": ["atlas"], "delegateAdmin": False},
      {"accesses": [{"type": "idempotent_write", "isAllowed": True}], "users": ["hbase", "nifi"], "delegateAdmin": False}])

  def test_groups_are_treated_as_users_are_and_an_empty_policy_gets_everything(self):
    wanted = [item([], ["publish"], groups=["public"]), item(["atlas"], ["consume"])]
    self.assertEqual(missing_policy_items(None, wanted), [
      {"accesses": [{"type": "publish", "isAllowed": True}], "groups": ["public"], "delegateAdmin": False},
      {"accesses": [{"type": "consume", "isAllowed": True}], "users": ["atlas"], "delegateAdmin": False}])
    self.assertEqual(missing_policy_items([item([], ["publish"], groups=["public"])], wanted),
                     [{"accesses": [{"type": "consume", "isAllowed": True}], "users": ["atlas"], "delegateAdmin": False}])

  def test_the_policy_is_read_then_written_whole_with_the_items_added(self):
    stored = {"id": 134, "service": "c1_kafka", "name": "Atlas Hive Hook Kafka Cluster ACL", "isEnabled": True,
              "resources": {"cluster": {"values": ["kafka-cluster"]}}, "description": "edited by an operator",
              "policyItems": [item(["hive", "atlas"], ALL)]}
    seen = []

    class Ranger(BaseHTTPRequestHandler):
      def log_message(self, *args):
        pass

      def answer(self, code, body):
        data = json.dumps(body).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

      def do_GET(self):
        seen.append(("GET", self.path, self.headers.get("Authorization")))
        if self.path == "/service/public/v2/api/service/c1_kafka/policy/Atlas%20Hive%20Hook%20Kafka%20Cluster%20ACL":
          return self.answer(200, stored)
        self.answer(404, {"msgDesc": "Not found"})

      def do_PUT(self):
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])).decode())
        seen.append(("PUT", self.path, body))
        stored.update(body)
        self.answer(200, body)

    server = HTTPServer(("127.0.0.1", 0), Ranger)
    thread = threading.Thread(target=server.serve_forever)
    thread.daemon = True
    thread.start()
    try:
      ranger = RangeradminV2(url="http://127.0.0.1:{0}".format(server.server_address[1]), skip_if_rangeradmin_down=False)
      wanted = {"service": "c1_kafka", "name": "Atlas Hive Hook Kafka Cluster ACL",
                "policyItems": [item(["hive", "atlas"], ALL), item(["hbase"], ["idempotent_write"])]}
      added = ranger.add_missing_policy_items_urllib2(wanted, "admin", "secret")
      self.assertEqual(added, [{"accesses": [{"type": "idempotent_write", "isAllowed": True}], "users": ["hbase"], "delegateAdmin": False}])
      put = [s for s in seen if s[0] == "PUT"]
      self.assertEqual(len(put), 1)
      self.assertEqual(put[0][1], "/service/public/v2/api/policy/134")
      # Written whole: what was there stays, the operator's description included; the new item comes last.
      self.assertEqual(put[0][2]["description"], "edited by an operator")
      self.assertEqual(put[0][2]["policyItems"], [item(["hive", "atlas"], ALL), added[0]])
      self.assertTrue(seen[0][2].startswith("Basic "))
      # A second run finds nothing to add and writes nothing; a policy that is not there is left to its creation.
      self.assertEqual(ranger.add_missing_policy_items_urllib2(wanted, "admin", "secret"), [])
      self.assertEqual(len([s for s in seen if s[0] == "PUT"]), 1)
      self.assertEqual(ranger.add_missing_policy_items_urllib2(dict(wanted, name="none"), "admin", "secret"), [])
    finally:
      server.shutdown()
      server.server_close()
