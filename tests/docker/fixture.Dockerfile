ARG WORKER_IMAGE=pi-bridge-worker:local
FROM ${WORKER_IMAGE} AS rpc
ARG TEST_RUN
LABEL dev.praml.pi-bridge.test=${TEST_RUN}
ARG WORKER_UID
ARG WORKER_GID
USER 0:0
RUN mv /usr/local/bin/pi /usr/local/bin/real-pi \
    && mv /usr/local/bin/pi-bridge-budget-pi /usr/local/bin/real-budget-pi \
    && ln -s /usr/local/bin/pi /usr/local/bin/pi-bridge-budget-pi
COPY --chmod=0555 fixture-pi.mjs /usr/local/bin/pi
COPY --chmod=0555 fixture-sdk-stub.mjs fixture-resume-provider.mjs /opt/pi-bridge/
COPY --chown=${WORKER_UID}:${WORKER_GID} parent-1.pom /opt/pi-bridge/maven-seed/fixture/parent/1/parent-1.pom
USER ${WORKER_UID}:${WORKER_GID}

FROM ${WORKER_IMAGE} AS ssh
USER 0:0
RUN sed -i 's|http://|https://|g' /etc/apt/sources.list.d/ubuntu.sources \
    && apt-get -o Acquire::Retries=1 -o Acquire::https::Timeout=15 update \
    && apt-get -o Acquire::Retries=1 -o Acquire::https::Timeout=15 install -y --no-install-recommends openssh-server \
    && rm -rf /var/lib/apt/lists/* /etc/ssh/ssh_host_* \
    && mkdir -p /run/sshd /fixture \
    && usermod -p '*' worker \
    && git init --bare /srv/allowed.git \
    && git init --bare /srv/denied.git \
    && chown -R worker /srv/allowed.git /srv/denied.git
COPY --chmod=0555 serve-test-repository /usr/local/bin/serve-test-repository
ENTRYPOINT ["/usr/sbin/sshd"]
