# syntax=docker/dockerfile:1.7
# 스펙 03 서비스 이미지. 빌드 컨텍스트는 저장소 루트다. 공용 java.Dockerfile과 같은 구조에 두 가지를 더했다:
#   - 진입점이 root로 시작해 쓰기 디렉터리(/var/lib/iiot/buffer, /var/lib/iiot/cmd)의 소유권을 맞춘 뒤 app(uid 1001)으로 내려간다
#   - 인자를 jar에 넘긴다 (시험 키트의 sign-cmd, journal-inspect, policy-check)
#   docker build -f l2-edge/containers/spec03-edge-runtime/docker/edge-java.Dockerfile --build-arg MODULE=uplink -t iiot/uplink-agent:dev .
#   단위 시험: 공용 build-support/docker/java.Dockerfile --target test (SPEC_DIR=l2-edge/containers/spec03-edge-runtime)

FROM gradle:8.10.2-jdk21 AS build
ARG MODULE
WORKDIR /src
COPY shared/spec00-contract shared/spec00-contract
COPY l2-edge/containers/spec03-edge-runtime l2-edge/containers/spec03-edge-runtime
RUN --mount=type=cache,target=/home/gradle/.gradle,sharing=shared \
    cd l2-edge/containers/spec03-edge-runtime && gradle --no-daemon -q -g /home/gradle/.gradle :${MODULE}:bootJar -x test \
 && mkdir -p /out && cp ${MODULE}/build/libs/*.jar /out/app.jar

FROM eclipse-temurin:21-jre AS runtime
RUN apt-get update && apt-get install -y --no-install-recommends curl && rm -rf /var/lib/apt/lists/* \
 && useradd --system --uid 1001 --create-home app \
 && mkdir -p /var/lib/iiot/buffer /var/lib/iiot/cmd && chown -R app:app /var/lib/iiot
WORKDIR /app
COPY --from=build /out/app.jar /app/app.jar
COPY l2-edge/containers/spec03-edge-runtime/docker/entrypoint.sh /entrypoint.sh
ENV JAVA_OPTS="-XX:MaxRAMPercentage=60 -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -Xss512k"
# root로 시작해 쓰기 디렉터리 소유권을 맞춘 뒤 uid 1001로 내려간다 (entrypoint.sh)
ENTRYPOINT ["/entrypoint.sh"]
