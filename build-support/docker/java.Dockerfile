# syntax=docker/dockerfile:1.7
# Java 서비스 공용 Dockerfile. 빌드 컨텍스트는 저장소 루트다.
#   SPEC_DIR = 파트 디렉터리 (자체 settings.gradle.kts가 있는 곳), MODULE = 그 안의 Gradle 경로
#   docker build -f build-support/docker/java.Dockerfile \
#     --build-arg SPEC_DIR=l35-dmz/spec04-site-stack --build-arg MODULE=bridge .
#   테스트만: --target test  (계약 라이브러리 테스트 + 모듈 테스트)

FROM gradle:8.10.2-jdk21 AS src
ARG SPEC_DIR
WORKDIR /src
COPY shared/spec00-contract shared/spec00-contract
COPY ${SPEC_DIR} ${SPEC_DIR}

FROM src AS test
ARG SPEC_DIR
ARG MODULE
RUN --mount=type=cache,target=/home/gradle/.gradle,sharing=shared \
    cd shared/spec00-contract && gradle --no-daemon -q -g /home/gradle/.gradle :iiot-contract:test \
 && if [ -n "${MODULE}" ]; then cd /src/${SPEC_DIR} && gradle --no-daemon -q -g /home/gradle/.gradle :${MODULE}:test; fi

FROM src AS build
ARG SPEC_DIR
ARG MODULE
RUN --mount=type=cache,target=/home/gradle/.gradle,sharing=shared \
    cd ${SPEC_DIR} && gradle --no-daemon -q -g /home/gradle/.gradle :${MODULE}:bootJar -x test \
 && mkdir -p /out \
 && cp "$(echo ${MODULE} | tr : /)"/build/libs/*.jar /out/app.jar

FROM eclipse-temurin:21-jre AS runtime
RUN apt-get update && apt-get install -y --no-install-recommends curl && rm -rf /var/lib/apt/lists/* \
 && useradd --system --uid 1001 --create-home app
WORKDIR /app
COPY --from=build /out/app.jar /app/app.jar
USER app
ENV JAVA_OPTS="-XX:MaxRAMPercentage=70 -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -Xss512k"
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
