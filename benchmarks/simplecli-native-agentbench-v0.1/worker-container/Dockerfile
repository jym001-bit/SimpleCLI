FROM eclipse-temurin:21-jre-alpine@sha256:326837fba06a8ff5482a17bafbd65319e64a6e997febb7c85ebe7e3f73c12b11

LABEL org.opencontainers.image.title="SimpleCLI Native AgentBench Candidate Worker"
LABEL org.opencontainers.image.description="Networkless runtime for a read-only mounted SimpleCLI Candidate jar"
LABEL com.simplecli.agentbench.role="candidate-worker"
LABEL com.simplecli.agentbench.scope="relay-worker-only"

USER root
RUN addgroup -S -g 10002 simplecliworker \
    && adduser -S -D -H -u 10002 -G simplecliworker -h /home/simplecli -s /sbin/nologin simplecliworker \
    && mkdir -p /workspace /home/simplecli /opt/simplecli \
    && chown 10002:10002 /workspace /home/simplecli \
    && chmod 0555 /opt/simplecli

ENV HOME=/home/simplecli \
    LANG=C.UTF-8 \
    LC_ALL=C.UTF-8

WORKDIR /workspace
USER simplecliworker:simplecliworker

ENTRYPOINT ["java"]
CMD ["-version"]
