# syntax=docker/dockerfile:1.7
# 스펙 03 서비스 이미지. 빌드 컨텍스트는 저장소 루트다. 공용 java.Dockerfile과 같은 구조에 두 가지를 더했다:
#   - 진입점이 root로 시작해 쓰기 디렉터리(/var/lib/iiot/buffer, /var/lib/iiot/cmd)의 소유권을 맞춘 뒤 app(uid 1001)으로 내려간다
#     (드라이버 서비스처럼 user: 1001로 시작하면 그대로 JVM을 띄운다)
#   - 인자를 jar에 넘긴다 (시험 키트의 sign-cmd, journal-inspect, policy-check)
#
#   이미지:       docker build -f l2-edge/containers/spec03-edge-runtime/docker/edge-java.Dockerfile --build-arg MODULE=uplink -t iiot/uplink-agent:dev .
#   단위 시험:    … --target test --build-arg MODULE=collector-host,cmd-agent,drivers:opcua .   (쉼표로 여러 모듈, 한 번의 Gradle 실행)
#   드라이버 팩:  … --target driver-packs -o type=local,dest=<디렉터리> .   → <디렉터리>/{opcua,modbus,lora,demo}/driver.tar.gz, pack/, tck-report.txt

FROM gradle:8.10.2-jdk21 AS src
WORKDIR /src
COPY shared/spec00-contract shared/spec00-contract
COPY l2-edge/containers/spec03-edge-runtime l2-edge/containers/spec03-edge-runtime

FROM src AS test
ARG MODULE
RUN --mount=type=cache,target=/home/gradle/.gradle,sharing=shared \
    cd l2-edge/containers/spec03-edge-runtime \
 && tasks="$(echo "${MODULE}" | tr ',' '\n' | sed '/^$/d; s/^/:/; s/$/:test/' | tr '\n' ' ')" \
; gradle --no-daemon --console=plain -g /home/gradle/.gradle $tasks; rc=$?; \
    for m in $(echo "${MODULE}" | tr ',' ' '); do \
      d="$(echo "$m" | tr : /)/build/test-results/test"; \
      [ -d "$d" ] && echo "[test] $m: $(cat $d/*.xml | grep -o '<testsuite [^>]*' | sed 's/.*tests="\([0-9]*\)".*failures="\([0-9]*\)".*errors="\([0-9]*\)".*/\1 \2 \3/' | awk '{t+=$1; f+=$2; e+=$3} END {print t" tests, "f" failures, "e" errors"}')"; \
      [ -f "$(echo "$m" | tr : /)/build/driver/tck-report.txt" ] && cat "$(echo "$m" | tr : /)/build/driver/tck-report.txt"; \
    done; exit $rc

FROM src AS build
ARG MODULE
RUN --mount=type=cache,target=/home/gradle/.gradle,sharing=shared \
    cd l2-edge/containers/spec03-edge-runtime && gradle --no-daemon -q -g /home/gradle/.gradle :${MODULE}:bootJar -x test \
 && mkdir -p /out && cp ${MODULE}/build/libs/*.jar /out/app.jar

# 공식 드라이버 팩 3종 + SDK 예제: driver.tar.gz, 풀린 팩(pack/), 적합성 시험 결과
FROM src AS driver-build
RUN --mount=type=cache,target=/home/gradle/.gradle,sharing=shared \
    cd l2-edge/containers/spec03-edge-runtime \
 && gradle --no-daemon -q -g /home/gradle/.gradle \
      :drivers:opcua:driverPack :drivers:modbus:driverPack :drivers:lora:driverPack :driver-sdk:example-driver:driverPack \
      :drivers:opcua:driverTck :drivers:modbus:driverTck :drivers:lora:driverTck :driver-sdk:example-driver:driverTck \
 && mkdir -p /out \
 && for d in drivers/opcua:opcua drivers/modbus:modbus drivers/lora:lora driver-sdk/example-driver:demo; do \
      src="${d%%:*}"; name="${d##*:}"; mkdir -p "/out/$name"; \
      cp "$src/build/driver/driver.tar.gz" "$src/build/driver/tck-report.txt" "/out/$name/"; \
      cp -r "$src/build/driver/pack" "/out/$name/pack"; \
    done

FROM scratch AS driver-packs
COPY --from=driver-build /out/ /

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
