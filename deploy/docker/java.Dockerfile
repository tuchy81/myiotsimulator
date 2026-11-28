# syntax=docker/dockerfile:1.7
# Java 서비스 공용 Dockerfile. MODULE에 Gradle 경로를 넘긴다 (예: hub:hub-service).
#   docker build -f deploy/docker/java.Dockerfile --build-arg MODULE=hub:hub-service .
#   테스트만: --target test

FROM gradle:8.10.2-jdk21 AS src
WORKDIR /src
COPY settings.gradle.kts build.gradle.kts gradle.properties ./
COPY contracts contracts
COPY edge edge
COPY site site
COPY hub hub
COPY sim sim

FROM src AS test
ARG MODULE
RUN --mount=type=cache,target=/home/gradle/.gradle,sharing=shared \
    gradle --no-daemon -q -g /home/gradle/.gradle :contracts:test ${MODULE:+:$MODULE:test}

FROM src AS build
ARG MODULE
RUN --mount=type=cache,target=/home/gradle/.gradle,sharing=shared \
    gradle --no-daemon -q -g /home/gradle/.gradle :${MODULE}:bootJar -x test \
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
