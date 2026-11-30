#!/usr/bin/env bash
# Actual Docker integration. Use a disposable Linux Docker daemon and synthetic credentials only.
set -euo pipefail
umask 077

cd "$(dirname "$0")/.."
artifact="${1:-target/pi-bridge-0.0.5-SNAPSHOT.jar}"
[[ -f "$artifact" && "$(id -u)" != 0 && "$(id -g)" != 0 ]]
if [[ "$artifact" == *.jar ]]; then
    bridge_cmd=(java --enable-native-access=ALL-UNNAMED -jar "$artifact")
else
    [[ -x "$artifact" ]]
    bridge_cmd=("$(realpath "$artifact")")
fi
unset DOCKER_CONTEXT
export PI_BRIDGE_DOCKER_SOCKET="${PI_BRIDGE_DOCKER_SOCKET:-/run/docker.sock}"
export DOCKER_HOST="unix://$PI_BRIDGE_DOCKER_SOCKET"
# Abort before allocating fixtures if the selected daemon is inaccessible.
docker info --format '{{.ID}}' >/dev/null

work=$(mktemp -d)
tag="pibridge-test-$(basename "$work" | tr '[:upper:]' '[:lower:]')"
fixture="$tag:rpc"
server="$tag-sshd"
base="$tag:worker"
ssh_image="$tag:ssh"
queue="$work/queue"
offline="$work/offline"
worker_pid=
scope_label=dev.praml.pi-bridge.queue

cleanup() {
    local rc=$? id dir scope ids volumes server_id cleanup_failed=0
    trap - EXIT
    set +e
    if [[ -n "$worker_pid" ]]; then
        kill -INT "$worker_pid" 2>/dev/null
        kill -TERM "$worker_pid" 2>/dev/null
        wait "$worker_pid" 2>/dev/null
    fi
    if ((rc != 0)); then
        [[ ! -f "$work/worker.err" ]] || tail -30 "$work/worker.err" >&2
        docker ps -a --filter "label=dev.praml.pi-bridge.test=$tag" >&2
        docker logs "$server" >&2
    fi
    ids=$(docker ps -aq --filter "label=dev.praml.pi-bridge.test=$tag") || cleanup_failed=1
    for id in $ids; do
        docker rm -fv "$id" >/dev/null || cleanup_failed=1
    done
    server_id=$(docker ps -aq --filter "name=^/$server$") || cleanup_failed=1
    [[ -z "$server_id" ]] || docker rm -fv "$server_id" >/dev/null || cleanup_failed=1
    volumes=$(docker volume ls -q --filter name=pibridge-cache-) || cleanup_failed=1
    for dir in "$queue" "$offline"; do
        if [[ -f "$dir/queue.sqlite" ]]; then
            scope=$(python3 -c 'import sqlite3,sys; row = sqlite3.connect(sys.argv[1]).execute("SELECT scope FROM docker_worker").fetchone(); print(row[0] if row else "")' "$dir/queue.sqlite") || cleanup_failed=1
            if [[ -n "$scope" ]] && grep -Fxq "pibridge-cache-$scope" <<<"$volumes"; then
                docker volume rm "pibridge-cache-$scope" >/dev/null || cleanup_failed=1
            fi
        fi
    done
    docker image rm "$fixture" "$ssh_image" "$base" >/dev/null 2>&1
    if ((cleanup_failed != 0)); then
        echo "Docker test cleanup could not be confirmed; retained synthetic fixtures in $work (test tag: $tag)" >&2
        exit 1
    fi
    rm -rf -- "$work"
    exit "$rc"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

args=(--build-arg "WORKER_UID=$(id -u)" --build-arg "WORKER_GID=$(id -g)")
docker build "${args[@]}" -t "$base" worker
docker build "${args[@]}" --build-arg "WORKER_IMAGE=$base" --build-arg "TEST_RUN=$tag" \
    -f tests/docker/fixture.Dockerfile --target rpc -t "$fixture" tests/docker
docker build --build-arg "WORKER_IMAGE=$base" -f tests/docker/fixture.Dockerfile --target ssh -t "$ssh_image" tests/docker

ssh-keygen -q -t ed25519 -N '' -f "$work/git_key"
ssh-keygen -q -t ed25519 -N '' -f "$work/server_key"
docker run -d --name "$server" --network bridge \
    --mount "type=bind,source=$work/server_key,target=/fixture/host_key,readonly" \
    --mount "type=bind,source=$work/git_key.pub,target=/fixture/authorized_keys,readonly" \
    "$ssh_image" -D -e -f /dev/null -p 2222 \
    -o HostKey=/fixture/host_key -o AuthorizedKeysFile=/fixture/authorized_keys \
    -o StrictModes=no -o UsePAM=no -o PubkeyAuthentication=yes -o PasswordAuthentication=no \
    -o KbdInteractiveAuthentication=no -o PermitRootLogin=no -o DisableForwarding=yes \
    -o ForceCommand=/usr/local/bin/serve-test-repository >/dev/null
ip=$(docker inspect --format '{{(index .NetworkSettings.Networks "bridge").IPAddress}}' "$server")
for ((i=0; i<50; i++)); do
    if docker logs "$server" 2>&1 | grep -q 'Server listening'; then break; fi
    sleep .1
done
printf '[%s]:2222 %s\n' "$ip" "$(cut -d' ' -f1-2 "$work/server_key.pub")" > "$work/known_hosts"
printf '%s\n' '{"fixture":{"type":"oauth","access":"synthetic-expired","refresh":"synthetic","expires":0}}' > "$work/auth.json"
printf '%s\n' 'must not be visible to the worker' > "$work/host-only"
export PI_BRIDGE_DOCKER_AUTH_FILE="$work/auth.json"
export PI_BRIDGE_DOCKER_SSH_KEY="$work/git_key"
export PI_BRIDGE_DOCKER_KNOWN_HOSTS="$work/known_hosts"
export PI_BRIDGE_DOCKER_NETWORK=bridge
export PI_BRIDGE_TEST_HOST_SECRET=synthetic
export SSH_AUTH_SOCK="$work/not-an-agent"
export GH_TOKEN=synthetic-host-only
export GH_CONFIG_DIR="$work/host-gh-config"
unset PI_BRIDGE_DOCKER_MODEL

bridge() { "${bridge_cmd[@]}" "$@"; }
start_worker() {
    "${bridge_cmd[@]}" worker docker "$1" "$fixture" "$2" >>"$work/worker.out" 2>>"$work/worker.err" &
    worker_pid=$!
}
stop_worker() {
    local signal=$1
    kill "-$signal" "$worker_pid"
    wait "$worker_pid" 2>/dev/null || :
    worker_pid=
}
submit() { printf '%s\n' "$3" | bridge submit "$1" "$2" | jq -er .id; }
expect() {
    local status
    for ((i=0; i<80; i++)); do
        status=$(bridge status "$1" "$2")
        if jq -e --arg desired "$3" '.task.state == $desired' <<<"$status" >/dev/null; then
            if [[ "$3" == SUCCEEDED ]]; then jq -e '.result.text == ["fixture-ok"]' <<<"$status" >/dev/null; fi
            return 0
        fi
        if jq -e '.task.state | test("^(FAILED|CANCELLED|INTERRUPTED|SUCCEEDED)$")' <<<"$status" >/dev/null; then
            break
        fi
        if [[ -n "$worker_pid" ]] && ! kill -0 "$worker_pid" 2>/dev/null; then
            echo 'Docker worker exited before reaching the expected task state' >&2
            break
        fi
        sleep .15
    done
    printf 'Expected %s; last status: %s\n' "$3" "$status" >&2
    return 1
}
active_container() {
    local id
    for ((i=0; i<80; i++)); do
        id=$(docker ps -q --filter "label=dev.praml.pi-bridge.test=$tag" --filter "name=$1")
        if [[ -n "$id" ]] && docker top "$id" -eo pid,args | grep -q 'sleep 180'; then
            echo "$id"
            return
        fi
        sleep .15
    done
    return 1
}
absent() {
    local ids
    ids=$(docker ps -aq --filter "label=dev.praml.pi-bridge.test=$tag" --filter "name=$1") || return 1
    [[ -z "$ids" ]]
}

echo 'Verify non-root, credential scope and refresh, host isolation, and persistent cache'
probe=$(submit "$queue" probe "probe $ip $work/host-only")
cache=$(submit "$queue" cache cache)
start_worker "$queue" 45
expect "$queue" "$probe" SUCCEEDED
expect "$queue" "$cache" SUCCEEDED
jq -e '.fixture.access == "synthetic-refreshed"' "$work/auth.json" >/dev/null
[[ ! -e "$work/auth.json.lock" ]]
absent "$probe"
absent "$cache"

echo 'Verify limits and cancellation remove PID namespace and container'
cancel=$(submit "$queue" cancel block)
cid=$(active_container "$cancel")
docker inspect "$cid" | jq -e '.[0] |
    .Config.User != "0:0" and
    .HostConfig.ReadonlyRootfs and (.HostConfig.Privileged | not) and
    .HostConfig.CapDrop == ["ALL"] and
    .HostConfig.NanoCpus == 2000000000 and .HostConfig.Memory == 2147483648 and
    .HostConfig.MemorySwap == .HostConfig.Memory and .HostConfig.PidsLimit == 128 and
    .HostConfig.LogConfig.Type == "none" and (.HostConfig.PortBindings // {}) == {} and
    (any(.Config.Env[]; test("^(GH_|GITHUB_TOKEN=)")) | not) and
    ([.Mounts[] | select(.Type == "bind") | .Destination] | sort) ==
        ["/credentials/git_key", "/credentials/known_hosts", "/pi-agent/auth.json"]' >/dev/null
bridge cancel "$queue" "$cancel" >/dev/null
expect "$queue" "$cancel" CANCELLED
absent "$cancel"

echo 'Verify hard-kill recovery before backlog; an old container and its detached child are removed'
orphan=$(submit "$queue" orphan block)
cid=$(active_container "$orphan")
scope=$(docker inspect --format "{{index .Config.Labels \"$scope_label\"}}" "$cid")
backlog=$(submit "$queue" backlog cache)
stop_worker KILL
docker inspect "$cid" >/dev/null
# The unsandboxed mode must not bypass container recovery.
if bridge worker run "$queue" /bin/false 1 > /dev/null 2>"$work/local.err"; then
    echo 'A local worker incorrectly accepted a Docker queue' >&2
    exit 1
fi
grep -q 'requires Docker recovery' "$work/local.err"
start_worker "$queue" 45
expect "$queue" "$orphan" INTERRUPTED
expect "$queue" "$backlog" SUCCEEDED
absent "$orphan"
docker volume inspect "pibridge-cache-$scope" >/dev/null
graceful=$(submit "$queue" graceful block)
active_container "$graceful" >/dev/null
stop_worker TERM
expect "$queue" "$graceful" INTERRUPTED
absent "$graceful"

echo 'Verify deadline, no-network mode, and no SSH credential mounts when omitted'
unset PI_BRIDGE_DOCKER_SSH_KEY PI_BRIDGE_DOCKER_KNOWN_HOSTS
export PI_BRIDGE_DOCKER_NETWORK=none
off=$(submit "$offline" off offline)
timed=$(submit "$offline" timed block)
start_worker "$offline" 5
expect "$offline" "$off" SUCCEEDED
expect "$offline" "$timed" FAILED
bridge status "$offline" "$timed" | jq -e '.audit[-1].reason == "TIMEOUT"' >/dev/null
absent "$off"
absent "$timed"
stop_worker TERM
echo 'Docker worker integration passed'
python3 -B tests/github-dispatch.py "$fixture" "${bridge_cmd[@]}"
