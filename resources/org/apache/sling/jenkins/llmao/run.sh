#!/bin/bash
# Licensed to the Apache Software Foundation (ASF) under one
# or more contributor license agreements.  See the NOTICE file
# distributed with this work for additional information
# regarding copyright ownership.  The ASF licenses this file
# to you under the Apache License, Version 2.0 (the
# "License"); you may not use this file except in compliance
# with the License.  You may obtain a copy of the License at
#
#   http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing,
# software distributed under the License is distributed on an
# "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
# KIND, either express or implied.  See the License for the
# specific language governing permissions and limitations
# under the License.

set -eu
export GIT_OPTIONAL_LOCKS=0

run_groovy=(java -cp '/opt/llmao/*' groovy.ui.GroovyMain /inputs/llmao.groovy)
case "$1" in
    in-verify|in-pi)
        # Each container has its own /tmp, so verification and Pi never share a home.
        export HOME=/tmp/home
        export MAVEN_CONFIG="$HOME/.m2" MAVEN_OPTS="-Duser.home=$HOME" MAVEN_ARGS='-B -ntp'
        mkdir -p "$MAVEN_CONFIG"
        git config --global --add safe.directory /workspace
        if [[ $1 == in-verify ]]; then exec timeout --kill-after=5s 900s mvn clean verify; fi

        export PI_CODING_AGENT_DIR=/tmp/pi-agent
        export PI_OFFLINE=1 PI_SKIP_VERSION_CHECK=1 PI_TELEMETRY=0
        export LLMAO_USAGE_FILE=/reports/llmao-usage.json
        mkdir -p "$PI_CODING_AGENT_DIR"
        cp /inputs/models.json /inputs/settings.json "$PI_CODING_AGENT_DIR/"

        # Keep skills and their references outside the editable checkout.
        timeout --kill-after=5s 120s git clone --depth 1 --filter=blob:none --sparse \
            --branch master https://github.com/apache/sling-whiteboard.git "$HOME/sling-whiteboard" >&2
        git -C "$HOME/sling-whiteboard" sparse-checkout set skills >&2
        printf 'Sling skills revision: ' >&2
        git -C "$HOME/sling-whiteboard" rev-parse HEAD >&2
        exec timeout --kill-after=5s 1500s "${run_groovy[@]}" pi
        ;;
    restore-checkout)
        # This workspace belongs to the dedicated job. HEAD was mounted
        # read-only during the edit and build, so it is still the tested base.
        git -C "$LLMAO_WORKSPACE" -c core.hooksPath=/dev/null restore --source=HEAD --staged --worktree -- .
        git -C "$LLMAO_WORKSPACE" clean -ffdx
        exit
        ;;
esac

action=$1
container=$LLMAO_CONTAINER
workspace_mount="type=bind,source=$LLMAO_WORKSPACE,target=/workspace"
workdir=/workspace
options=()
git_mount=()
command=("${run_groovy[@]}" "$action")
case "$action" in
    prepare-parent|update-parent|check-parent|verify-build|pi)
        git_mount=(--mount "type=bind,source=$LLMAO_WORKSPACE/.git,target=/workspace/.git,readonly")
        if [[ $action == pi ]]; then
            options+=(--env LLMAO_PAT --env LLMAO_MODEL --mount "type=bind,source=$LLMAO_REPORT_DIR,target=/reports")
            command=(bash /inputs/run.sh in-pi)
        else
            container+=-verify
            if [[ $action == verify-build ]]; then command=(bash /inputs/run.sh in-verify); fi
        fi
        ;;
    prepare-publication|publish)
        container+=-publish
        workdir=/tmp
        if [[ $action == publish ]]; then
            workspace_mount+=,readonly
            options+=(--env LLMAO_GITHUB_PAT)
            mkdir -p publication
        fi
        ;;
    *) echo 'Unknown LLMAO action.' >&2; exit 1 ;;
esac

# Docker containers outlive their client process unless explicitly stopped.
cleanup() { docker rm --force "$container" >/dev/null 2>&1 || true; }

if [[ $action == pi || $action == prepare-parent ]]; then
    checkout_status=$(git -C "$LLMAO_WORKSPACE" status --porcelain)
    if [[ -n $checkout_status ]]; then
        echo "The project checkout must be clean before running $action." >&2
        exit 1
    fi
fi
trap cleanup EXIT HUP INT TERM

run() {
    docker run --rm --init \
        --name "$container" \
        --user "$(id -u):$(id -g)" \
        --read-only --tmpfs /tmp:rw,nosuid,nodev,mode=1777 \
        "${options[@]}" \
        --mount "type=bind,source=$(pwd)/inputs,target=/inputs,readonly" \
        --mount "$workspace_mount" \
        "${git_mount[@]}" \
        --workdir "$workdir" \
        "$LLMAO_IMAGE" "${command[@]}"
}

case "$action" in
    publish) run > publication/pull-request.json; exit ;;
    pi) mkdir -p "$LLMAO_REPORT_DIR"; status=0; run || status=$? ;;
    *) run; exit ;;
esac

# Report partial edits on failure as well. Include new files without staging
# them, and disable external diff drivers/text converters from the checkout.
printf 'Pi project diff (exit code %s):\n' "$status"
git --no-pager -C "$LLMAO_WORKSPACE" diff --no-ext-diff --no-textconv --binary HEAD --
while IFS= read -r -d '' file; do
    git --no-pager -C "$LLMAO_WORKSPACE" diff --no-ext-diff --no-textconv \
        --no-index --binary -- /dev/null "$file" || test "$?" -eq 1
done < <(git -C "$LLMAO_WORKSPACE" ls-files --others --exclude-standard -z)
if [ -z "$(git -C "$LLMAO_WORKSPACE" status --porcelain)" ]; then
    echo 'No project changes.'
fi

exit "$status"
