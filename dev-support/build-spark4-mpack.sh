#!/usr/bin/env bash
#
# Licensed to the Apache Software Foundation (ASF) under one or more
# contributor license agreements.  See the NOTICE file distributed with
# this work for additional information regarding copyright ownership.
# The ASF licenses this file to You under the Apache License, Version 2.0
# (the "License"); you may not use this file except in compliance with
# the License.  You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#
# Packages the Spark 4 service of the ODP 1.3 stack as a standalone Ambari management pack.
#
# The service definition lives in the ODP 1.3 stack (stacks/ODP/1.3/services/SPARK4), which is what an
# Ambari server built from this repository ships. This script produces the same definition as an mpack,
# for an Ambari server whose stack resources do not include SPARK4 yet:
#
#   ambari-server install-mpack --mpack=ambari-mpacks-spark4-<version>.tar.gz --verbose
#
# The mpack is a stack addon: it registers SPARK4 for the ODP 1.3 stack, so do not install it on a server
# that already serves SPARK4 from its stack resources (Ambari would load the service twice).
#
# Usage: dev-support/build-spark4-mpack.sh [OUT_DIR]
#
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
STACK_VERSION="${STACK_VERSION:-1.3.2.0}"
STACK_SERIES="${STACK_SERIES:-1.3}"
SERVICE_VERSION="${SERVICE_VERSION:-4.2.1}"
BUILD_NUMBER="${BUILD_NUMBER:-1}"
# The Ambari releases that serve ODP 1.3 (2.7.11.0.0-*). install-mpack enforces this through
# setupMpacks.py, which reads the snake_case prerequisites keys (min_ambari_version,
# max_ambari_version, min_stack_versions); the dashed spellings used by the older contrib mpacks
# are not read at all and silently skipped.
MIN_AMBARI_VERSION="${MIN_AMBARI_VERSION:-2.7.11.0}"
# max_ambari_version is only written when it is set. setupMpacks.py runs compare_versions() on the
# value whenever the key exists, and an empty string makes it raise
# "ValueError: invalid literal for int() with base 10: ''" — the mpack would not install at all.
MAX_AMBARI_VERSION="${MAX_AMBARI_VERSION:-}"
MPACK_VERSION="${SERVICE_VERSION}.${STACK_VERSION}-${BUILD_NUMBER}"
OUT_DIR="${1:-${REPO_ROOT}/build/mpacks}"

SERVICE_SRC="${REPO_ROOT}/ambari-server/src/main/resources/stacks/ODP/${STACK_SERIES}/services/SPARK4"
MPACK_DIR="ambari-mpacks-spark4-${MPACK_VERSION}"
STAGE_DIR="${OUT_DIR}/${MPACK_DIR}"
TARBALL="${OUT_DIR}/${MPACK_DIR}.tar.gz"

if [ ! -d "${SERVICE_SRC}" ]; then
  echo "ERROR: the SPARK4 service definition is missing: ${SERVICE_SRC}" >&2
  exit 1
fi

echo "Staging ${MPACK_DIR} in ${OUT_DIR}"
rm -rf "${STAGE_DIR}" "${TARBALL}"
mkdir -p "${STAGE_DIR}/common-services/SPARK4/${SERVICE_VERSION}" \
         "${STAGE_DIR}/addon-services/SPARK4/${SERVICE_VERSION}"

# the service definition, without the build artifacts of the stack resources
tar -C "${SERVICE_SRC}" -cf - . | tar -C "${STAGE_DIR}/common-services/SPARK4/${SERVICE_VERSION}" -xf -
find "${STAGE_DIR}/common-services/SPARK4/${SERVICE_VERSION}" \
  \( -name '__pycache__' -o -name '*.pyc' -o -name '*.pyo' -o -name 'archive.zip' -o -name '.hash' \) -prune -exec rm -rf {} +

# The mpack registers SPARK4 as a common service (the addon metainfo below extends
# common-services/SPARK4/<version>): the agent resolves a relative alert path under cache/stacks and
# then cache/common-services (ambari_agent/alerts/script_alert.py), so the script alerts must point
# at the common-services path here. The definition in the stack keeps the stack path
# (ODP/<stack_series>/services/SPARK4/...), which is what an Ambari server that ships SPARK4 from
# its stack resources resolves.
sed -i "s#\"path\": \"ODP/${STACK_SERIES}/services/SPARK4/#\"path\": \"SPARK4/${SERVICE_VERSION}/#" \
  "${STAGE_DIR}/common-services/SPARK4/${SERVICE_VERSION}/alerts.json"

# the addon points the stack at the service definition
cat > "${STAGE_DIR}/addon-services/SPARK4/${SERVICE_VERSION}/metainfo.xml" <<EOF
<?xml version="1.0"?>
<metainfo>
    <schemaVersion>2.0</schemaVersion>
    <services>
        <service>
            <name>SPARK4</name>
            <version>${SERVICE_VERSION}</version>
            <extends>common-services/SPARK4/${SERVICE_VERSION}</extends>
        </service>
    </services>
</metainfo>
EOF

# min_ambari_version is mandatory, max_ambari_version optional: the key must be absent rather than
# empty, setupMpacks.py comparing it with compare_versions() whenever it is present
MPACK_PREREQUISITES="    \"min_ambari_version\": \"${MIN_AMBARI_VERSION}\","
if [ -n "${MAX_AMBARI_VERSION}" ]; then
  MPACK_PREREQUISITES="${MPACK_PREREQUISITES}
    \"max_ambari_version\": \"${MAX_AMBARI_VERSION}\","
fi

cat > "${STAGE_DIR}/mpack.json" <<EOF
{
  "name": "ambari-spark4-mpack",
  "prerequisites": {
${MPACK_PREREQUISITES}
    "min_stack_versions": [
      {
        "stack_name": "ODP",
        "stack_version": "${STACK_SERIES}"
      }
    ]
  },
  "artifacts": [
    {
      "type": "service-definitions",
      "name": "ambari-common-services",
      "source_dir": "common-services"
    },
    {
      "service_versions_map": [
        {
          "service_name": "SPARK4",
          "applicable_stacks": [
            {
              "stack_name": "ODP",
              "stack_version": "${STACK_SERIES}"
            }
          ],
          "service_version": "${SERVICE_VERSION}"
        }
      ],
      "type": "stack-addon-service-definitions",
      "name": "ambari-addon-services",
      "source_dir": "addon-services"
    }
  ],
  "version": "${MPACK_VERSION}",
  "type": "full-release",
  "description": "Ambari Management Pack for Apache Spark ${SERVICE_VERSION} (ODP ${STACK_SERIES})"
}
EOF

cp "${REPO_ROOT}/LICENSE.txt" "${STAGE_DIR}/LICENSE.txt"

tar -C "${OUT_DIR}" -czf "${TARBALL}" "${MPACK_DIR}"
echo "Built ${TARBALL}"
tar tzf "${TARBALL}" | sed -n '1,10p'
