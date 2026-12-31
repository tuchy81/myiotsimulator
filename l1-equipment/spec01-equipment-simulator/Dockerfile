# syntax=docker/dockerfile:1.7
# 설비 시뮬레이터 이미지 (스펙 01 §3: 컨테이너 이미지 1개). 빌드 컨텍스트는 저장소 루트다.
#   docker build -f l1-equipment/spec01-equipment-simulator/Dockerfile -t iiot/equipment-simulator:dev .
#   단위 테스트만: --target test
ARG SPEC_DIR=l1-equipment/spec01-equipment-simulator

# ---- 화면 (Vue 3) ----
FROM node:20-alpine AS ui
ARG SPEC_DIR
WORKDIR /w
COPY ${SPEC_DIR}/ui/package.json ${SPEC_DIR}/ui/package-lock.json* ./
RUN --mount=type=cache,target=/root/.npm if [ -f package-lock.json ]; then npm ci; else npm install; fi
COPY ${SPEC_DIR}/ui/ ./
RUN npm run build

# ---- Java 소스 ----
FROM gradle:8.10.2-jdk21 AS src
ARG SPEC_DIR
WORKDIR /src
COPY shared/spec00-contract shared/spec00-contract
COPY ${SPEC_DIR}/settings.gradle.kts ${SPEC_DIR}/build.gradle.kts ${SPEC_DIR}/gradle.properties ${SPEC_DIR}/
COPY ${SPEC_DIR}/simulator ${SPEC_DIR}/simulator
COPY ${SPEC_DIR}/config ${SPEC_DIR}/config
COPY ${SPEC_DIR}/csv ${SPEC_DIR}/csv

# ---- 단위 테스트 (결과 요약을 출력한다) ----
FROM src AS test
ARG SPEC_DIR
RUN --mount=type=cache,target=/home/gradle/.gradle,sharing=shared \
    cd ${SPEC_DIR} && (gradle --no-daemon -q -g /home/gradle/.gradle :simulator:test; echo $? > /tmp/rc) \
 && for f in simulator/build/test-results/test/*.xml; do grep -o '<testsuite name="[^"]*" tests="[0-9]*" skipped="[0-9]*" failures="[0-9]*" errors="[0-9]*"' "$f" || true; done \
 && (grep -h -o '<failure message="[^"]\{0,400\}' simulator/build/test-results/test/*.xml | sort | uniq -c | head -40 || true) \
 && exit "$(cat /tmp/rc)"

# ---- 실행 파일 (Vue 빌드 결과를 Spring static에 넣는다) ----
FROM src AS build
ARG SPEC_DIR
COPY --from=ui /w/dist ${SPEC_DIR}/simulator/src/main/resources/static
RUN --mount=type=cache,target=/home/gradle/.gradle,sharing=shared \
    cd ${SPEC_DIR} && gradle --no-daemon -q -g /home/gradle/.gradle :simulator:bootJar -x test \
 && mkdir -p /out && cp simulator/build/libs/*.jar /out/app.jar

FROM eclipse-temurin:21-jre AS runtime
ARG SPEC_DIR
RUN apt-get update && apt-get install -y --no-install-recommends curl && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY --from=build /out/app.jar /app/app.jar
# 기본 설정·시나리오·예제 CSV. compose에서 같은 경로에 볼륨을 덮어쓸 수 있다.
COPY ${SPEC_DIR}/config /etc/sim
COPY ${SPEC_DIR}/csv /var/sim/csv
# 프로토콜 서버 플러그인 jar를 놓는 곳 (B16-9). 이미지를 다시 빌드하지 않고 볼륨으로 넣는다.
RUN mkdir -p /opt/sim/plugins
ENV LOADER_PATH=/opt/sim/plugins
# Modbus 502–521 (1024 미만) 바인딩 때문에 root로 돈다. 개발·시험 환경 전용이다 (스펙 01 §9).
ENV JAVA_OPTS="-XX:MaxRAMPercentage=65 -XX:+UseSerialGC -Xss512k"
EXPOSE 8090 4840-4859 502-521
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
