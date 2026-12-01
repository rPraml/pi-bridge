# Build with worker/ as the build context; never pass credentials to docker build.
FROM node:24.22.3-bookworm-slim AS node
FROM maven:3.10.2-eclipse-temurin-25-noble

ARG WORKER_UID=1000
ARG WORKER_GID=1000
COPY --from=node /usr/local/bin/node /usr/local/bin/node
COPY --from=node /usr/local/lib/node_modules/npm /usr/local/lib/node_modules/npm
RUN ln -s ../lib/node_modules/npm/bin/npm-cli.js /usr/local/bin/npm \
    && ln -s ../lib/node_modules/npm/bin/npx-cli.js /usr/local/bin/npx \
    && npm install --global --no-audit --no-fund @earendil-works/pi-coding-agent@1.7.0 \
    && npm cache clean --force \
    && if getent passwd ubuntu >/dev/null; then userdel ubuntu; fi \
    && { getent group "${WORKER_GID}" >/dev/null || groupadd -g "${WORKER_GID}" worker; } \
    && useradd -M -d /home/worker -s /bin/sh -u "${WORKER_UID}" -g "${WORKER_GID}" worker \
    && install -d -o "${WORKER_UID}" -g "${WORKER_GID}" /home/worker /workspace /cache /cache/npm /cache/maven \
    && mkdir -p /pi-agent /credentials
COPY --chmod=0555 pi-bridge-worker /usr/local/bin/pi-bridge-worker
COPY --chmod=0555 pi-bridge-budget-worker /usr/local/bin/pi-bridge-budget-worker
COPY --chmod=0555 execution-budget.mjs budget-runtime.mjs install-budget-hook.mjs /opt/pi-bridge/
RUN node /opt/pi-bridge/install-budget-hook.mjs /usr/local/lib/node_modules/@earendil-works \
    && ln -s /usr/local/lib/node_modules/@earendil-works/pi-coding-agent/dist/cli.js /usr/local/bin/pi-bridge-budget-pi

ENV HOME=/home/worker \
    TMPDIR=/tmp \
    PI_CODING_AGENT_DIR=/pi-agent \
    MAVEN_CONFIG=/home/worker/.m2 \
    MAVEN_OPTS=-Dmaven.repo.local=/cache/maven \
    npm_config_cache=/cache/npm \
    GIT_CONFIG_NOSYSTEM=1 \
    GIT_CONFIG_GLOBAL=/dev/null \
    GIT_TERMINAL_PROMPT=0 \
    GIT_SSH_COMMAND="ssh -F /dev/null -o IdentitiesOnly=yes -o IdentityAgent=none -o BatchMode=yes -o StrictHostKeyChecking=yes -o UserKnownHostsFile=/credentials/known_hosts -o GlobalKnownHostsFile=/dev/null -i /credentials/git_key"

USER ${WORKER_UID}:${WORKER_GID}
WORKDIR /workspace
ENTRYPOINT ["/usr/local/bin/pi-bridge-worker"]
CMD ["--version"]
