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

import time

from resource_management.core.logger import Logger
from resource_management.core.resources.system import Execute
from resource_management.libraries.functions.default import default
from resource_management.core.exceptions import Fail
import utils
from resource_management.libraries.functions.get_user_call_output import get_user_call_output
from ambari_commons.constants import UPGRADE_TYPE_NON_ROLLING
import ambari_simplejson as json
import namenode_ha_state
from namenode_ha_state import NAMENODE_STATE, NamenodeHAState
from utils import get_dfsadmin_base_command


def post_upgrade_check():
  """
  Ensure all journal nodes are up and quorum is established during Rolling Upgrade.
  :return:
  """
  import params
  Logger.info("Ensuring Journalnode quorum is established")

  if params.security_enabled:
    # We establish HDFS identity instead of JN Kerberos identity
    # since this is an administrative HDFS call that requires the HDFS administrator user to perform.
    Execute(params.hdfs_kinit_cmd, user=params.hdfs_user)

  time.sleep(5)
  hdfs_roll_edits()
  time.sleep(5)

  all_journal_node_hosts = default("/clusterHostInfo/journalnode_hosts", [])

  if len(all_journal_node_hosts) < 3:
    raise Fail("Need at least 3 Journalnodes to maintain a quorum")

  try:
    namenode_ha = namenode_ha_state.NamenodeHAState()
  except ValueError as err:
    raise Fail("Could not retrieve Namenode HA addresses. Error: " + str(err))

  Logger.info(str(namenode_ha))
  nn_address = namenode_ha.get_address(NAMENODE_STATE.ACTIVE)

  nn_data = utils.get_jmx_data(nn_address, 'org.apache.hadoop.hdfs.server.namenode.FSNamesystem', 'JournalTransactionInfo',
                         namenode_ha.is_encrypted(), params.security_enabled)
  if not nn_data:
    raise Fail("Could not retrieve JournalTransactionInfo from JMX")

  try:
    last_txn_id = int(nn_data['LastAppliedOrWrittenTxId'])
    success = ensure_jns_have_new_txn(all_journal_node_hosts, last_txn_id)

    if not success:
      raise Fail("Could not ensure that all Journal nodes have a new log transaction id")
  except KeyError:
    raise Fail("JournalTransactionInfo does not have key LastAppliedOrWrittenTxId from JMX info")


def wait_for_this_jn_to_sync(env, upgrade_type=None):
  """
  Block until the JournalNode on THIS host has caught up with the edit-log
  writer (CurrentLagTxns == 0), so that a rolling restart does not move on to
  the next JournalNode while this one is still behind.

  Only runs when NameNode HA is enabled, never during the initial cluster start
  or an express upgrade, and stops as soon as the JournalNode shows that no
  NameNode writes to it (the NameNodes start after the JournalNodes in a full
  start): there is nothing to sync against then. Bounded by a configurable
  timeout; if the JournalNode is still lagging when the timeout elapses the
  restart is failed so the rolling restart halts instead of cascading.
  """
  import params
  env.set_params(params)

  # nothing to sync in a non-HA cluster
  if not params.dfs_ha_enabled:
    Logger.info("NameNode HA is not enabled; skipping JournalNode sync wait")
    return

  # on a fresh cluster the JMX lag bean is not meaningful yet
  if params.command_phase == "INITIAL_START":
    Logger.info("INITIAL_START phase; skipping JournalNode sync wait")
    return

  # an express upgrade stops every NameNode before restarting the JournalNodes
  if upgrade_type == UPGRADE_TYPE_NON_ROLLING:
    Logger.info("Express upgrade: the NameNodes are stopped; skipping JournalNode sync wait")
    return

  if params.journalnode_port is None:
    Logger.warning("Could not determine JournalNode port; skipping JournalNode sync wait")
    return

  name_service = params.dfs_ha_nameservices
  if name_service is None:
    Logger.warning("Could not determine nameservice; skipping JournalNode sync wait")
    return
  # federation: the CurrentLagTxns bean is per nameservice, use the first one
  name_service = name_service.split(',')[0].strip()

  protocol = "https" if params.https_only else "http"
  qry = "{0}://{1}:{2}/jmx?qry=Hadoop:service=JournalNode,name=Journal-{3}".format(
    protocol, params.hostname, params.journalnode_port, name_service)

  timeout_secs = int(default("/configurations/hdfs-site/dfs.journalnode.sync.wait.timeout.secs", 180))
  step_secs = int(default("/configurations/hdfs-site/dfs.journalnode.sync.wait.interval.secs", 10))
  if step_secs <= 0:
    step_secs = 10
  iterations = max(1, int(timeout_secs / step_secs))

  if params.security_enabled:
    # The JMX query authenticates as the HDFS user with SPNEGO. Without a valid ticket in its cache (a cold start
    # after the cluster was stopped longer than the ticket lifetime) the JournalNode answers 401 to every try, which
    # cannot be told from a JournalNode still starting: the wait would last its whole timeout.
    Execute(params.hdfs_kinit_cmd, user=params.hdfs_user)

  Logger.info("Waiting for JournalNode %s to reach CurrentLagTxns=0 (timeout %ds)" % (params.hostname, timeout_secs))
  last_lag = None
  for i in range(iterations):
    state, lag = read_journal_lag(qry, params.security_enabled, params.hdfs_user, params.https_only)
    if state == JN_NO_WRITER:
      Logger.info("No NameNode writes to JournalNode %s yet (no Journal-%s bean); skipping JournalNode sync wait"
                  % (params.hostname, name_service))
      return
    if state == JN_DOWN:
      Logger.info("Try %d/%d: JournalNode lag not readable yet (%s)" % (i + 1, iterations, lag))
    else:
      last_lag = int(lag)
      if last_lag <= 0:
        Logger.info("JournalNode %s is in sync (CurrentLagTxns=0)" % params.hostname)
        return
      Logger.info("Try %d/%d: JournalNode %s CurrentLagTxns=%d, waiting" % (i + 1, iterations, params.hostname, last_lag))
    time.sleep(step_secs)

  if last_lag is None:
    # never got a reading (JN JMX unreachable the whole time) - do not block the
    # restart on a measurement we could not take; the sync-lag alert will catch it
    Logger.warning("Could not read JournalNode CurrentLagTxns within %ds; proceeding without a sync guarantee" % timeout_secs)
    return

  raise Fail("JournalNode %s is still lagging (CurrentLagTxns=%d) after %ds; halting rolling restart" % (
    params.hostname, last_lag, timeout_secs))


JN_DOWN = "down"
JN_NO_WRITER = "no-writer"
JN_LAG = "lag"


def read_journal_lag(qry, security_enabled, run_user, https):
  """
  :return: (JN_DOWN, reason) while the JournalNode gives no JMX answer (still starting, or refusing the query),
           (JN_NO_WRITER, None) when it answers without the journal bean: no NameNode has written to it yet,
           (JN_LAG, CurrentLagTxns) otherwise
  """
  cmd = ['curl', '--negotiate', '-u', ':', '-s'] if security_enabled else ['curl', '-s']
  if https:
    cmd.append('-k')
  cmd.append(qry)
  try:
    _, data, _ = get_user_call_output(cmd, user=run_user, quiet=True)
  except Exception:
    return JN_DOWN, "no answer"
  if not data or not data.strip():
    return JN_DOWN, "no answer"
  try:
    beans = json.loads(data).get('beans')
  except Exception:
    # an HTTP error page instead of JSON: say which one, so a refused query is not taken for a JournalNode starting
    if "401" in data:
      return JN_DOWN, "HTTP 401: no valid Kerberos ticket for %s" % run_user
    return JN_DOWN, "not a JMX answer: %s" % " ".join(data.split())[:80]
  if beans is None:
    return JN_DOWN, "no beans in the JMX answer"
  if not beans or beans[0].get('CurrentLagTxns') is None:
    return JN_NO_WRITER, None
  return JN_LAG, int(beans[0]['CurrentLagTxns'])


def hdfs_roll_edits():
  """
  HDFS_CLIENT needs to be a dependency of JOURNALNODE
  Roll the logs so that Namenode will be able to connect to the Journalnode.
  Must kinit before calling this command.
  """
  import params

  # TODO, this will need to be doc'ed since existing clusters will need HDFS_CLIENT on all JOURNALNODE hosts
  dfsadmin_base_command = get_dfsadmin_base_command('hdfs')
  command = dfsadmin_base_command + ' -rollEdits'
  Execute(command, user=params.hdfs_user, tries=1)


def ensure_jns_have_new_txn(nodelist, last_txn_id):
  """
  :param nodelist: List of Journalnodes
  :param last_txn_id: Integer of last transaction id
  :return: Return true on success, false otherwise
  """
  import params

  jn_uri = default("/configurations/hdfs-site/dfs.namenode.shared.edits.dir", None)

  if jn_uri is None:
    raise Fail("No JournalNode URI found at hdfs-site/dfs.namenode.shared.edits.dir")

  nodes = []
  for node in nodelist:
    if node in jn_uri:
      nodes.append(node)

  num_of_jns = len(nodes)
  actual_txn_ids = {}
  jns_updated = 0

  if params.journalnode_address is None:
    raise Fail("Could not retrieve JournalNode address")

  if params.journalnode_port is None:
    raise Fail("Could not retrieve JournalNode port")

  time_out_secs = 3 * 60
  step_time_secs = 10
  iterations = int(time_out_secs/step_time_secs)

  protocol = "https" if params.https_only else "http"

  Logger.info("Checking if all JournalNodes are updated.")
  for i in range(iterations):
    Logger.info('Try %d out of %d' % (i+1, iterations))
    for node in nodes:
      # if all JNS are updated break
      if jns_updated == num_of_jns:
        Logger.info("All journal nodes are updated")
        return True

      # JN already meets condition, skip it
      if node in actual_txn_ids and actual_txn_ids[node] and actual_txn_ids[node] >= last_txn_id:
        continue

      url = '%s://%s:%s' % (protocol, node, params.journalnode_port)
      data = utils.get_jmx_data(url, 'Journal-', 'LastWrittenTxId', params.https_only, params.security_enabled)
      if data:
        actual_txn_ids[node] = int(data)
        if actual_txn_ids[node] >= last_txn_id:
          Logger.info("JournalNode %s has a higher transaction id: %s" % (node, str(data)))
          jns_updated += 1
        else:
          Logger.info("JournalNode %s is still on transaction id: %s" % (node, str(data)))

    Logger.info("Sleeping for %d secs" % step_time_secs)
    time.sleep(step_time_secs)

  return jns_updated == num_of_jns