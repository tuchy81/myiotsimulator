# syntax=docker/dockerfile:1.7
# 스펙 02 (C15 iiot-agent, Go). 빌드 컨텍스트는 저장소 루트다 (CONVENTIONS §2).
#   docker build -f l2-edge/host/spec02-deploy-agent/Dockerfile --target test .
#   docker build -f l2-edge/host/spec02-deploy-agent/Dockerfile --target bundlectl -t iiot/bundlectl:dev .
#   docker build -f l2-edge/host/spec02-deploy-agent/Dockerfile --target mock-est  -t iiot/mock-est:dev .
#   docker build -f l2-edge/host/spec02-deploy-agent/Dockerfile --target edge-host -t iiot/edge-host:dev .
#   운영 빌드(--dev 거부) deb: packaging/build-deb.sh

FROM golang:1.23-alpine AS src
WORKDIR /src
COPY l2-edge/host/spec02-deploy-agent/go.mod l2-edge/host/spec02-deploy-agent/go.sum ./
RUN --mount=type=cache,target=/go/pkg/mod go mod download
COPY l2-edge/host/spec02-deploy-agent/ ./

FROM src AS test
# 계약 공용 시험 벡터 (B16 S0-20·S0-21). internal/testvectors 가 위 디렉터리로 올라가며 찾는다
COPY shared/spec00-contract/schemas/test-vectors/ /shared/spec00-contract/schemas/test-vectors/
RUN --mount=type=cache,target=/go/pkg/mod --mount=type=cache,target=/root/.cache/go-build \
    (gofmt -l . | tee /tmp/fmt.txt; test ! -s /tmp/fmt.txt) && go vet ./... && go test ./... && go vet -tags prod ./cmd/...

# VERSION 을 주지 않으면 코드의 버전 상수(internal/version/version.go)를 쓴다 (감사 B-01: 빌드 기본값이 코드와 어긋나지 않게).
# 개발 빌드: --dev 허용
FROM src AS build
ARG VERSION=
RUN --mount=type=cache,target=/go/pkg/mod --mount=type=cache,target=/root/.cache/go-build \
    V=${VERSION:-$(sed -n 's/^var Version = "\(.*\)"$/\1/p' internal/version/version.go)} && test -n "$V" && \
    CGO_ENABLED=0 go build -trimpath -ldflags "-s -w -X github.com/myiot/iiot-agent/internal/version.Version=${V}" \
      -o /bin-out/ ./cmd/iiot-agent ./cmd/bundlectl ./testkit/mock-est

# 운영 빌드: -tags prod (--dev 실행 거부, 스펙 02 §9)
FROM src AS build-prod
ARG VERSION=
RUN --mount=type=cache,target=/go/pkg/mod --mount=type=cache,target=/root/.cache/go-build \
    V=${VERSION:-$(sed -n 's/^var Version = "\(.*\)"$/\1/p' internal/version/version.go)} && test -n "$V" && \
    CGO_ENABLED=0 go build -trimpath -tags prod -ldflags "-s -w -X github.com/myiot/iiot-agent/internal/version.Version=${V}" \
      -o /bin-out/ ./cmd/iiot-agent && mkdir -p /meta && echo "$V" > /meta/VERSION

FROM alpine:3.20 AS bundlectl
COPY --from=build /bin-out/bundlectl /usr/local/bin/bundlectl
ENTRYPOINT ["bundlectl"]

FROM alpine:3.20 AS mock-est
RUN apk add --no-cache curl
COPY --from=build /bin-out/mock-est /usr/local/bin/mock-est
EXPOSE 8443
HEALTHCHECK --interval=5s --timeout=3s --retries=10 CMD curl -fsk https://localhost:8443/healthz || exit 1
ENTRYPOINT ["mock-est"]

# 엣지 호스트 흉내 (Compose 환경 전용, privileged DinD). 운영에 쓰지 않는다.
FROM docker:27-dind AS edge-host
RUN apk add --no-cache curl
COPY --from=build /bin-out/iiot-agent /usr/bin/iiot-agent
COPY l2-edge/host/spec02-deploy-agent/testkit/edge-host/entrypoint.sh /usr/local/bin/edge-host-entrypoint.sh
RUN chmod +x /usr/local/bin/edge-host-entrypoint.sh
ENV IIOT_DEV=1 DOCKER_TLS_CERTDIR="" IIOT_AGENT_LOG=/var/log/iiot-agent.log
VOLUME ["/var/lib/docker", "/var/lib/iiot/buffer"]
HEALTHCHECK --interval=5s --timeout=5s --retries=24 CMD docker info >/dev/null 2>&1 || exit 1
ENTRYPOINT ["/usr/local/bin/edge-host-entrypoint.sh"]

# deb 패키지 (운영 빌드 바이너리 + systemd 유닛)
FROM alpine:3.20 AS deb
RUN apk add --no-cache dpkg
WORKDIR /work
COPY --from=build-prod /bin-out/iiot-agent pkg/usr/bin/iiot-agent
COPY --from=build-prod /meta/VERSION VERSION
COPY l2-edge/host/spec02-deploy-agent/packaging/iiot-agent.service pkg/lib/systemd/system/iiot-agent.service
COPY l2-edge/host/spec02-deploy-agent/packaging/deb/ pkg/DEBIAN/
RUN VERSION=$(cat VERSION) && sed -i "s/@VERSION@/${VERSION}/" pkg/DEBIAN/control \
 && chmod 0755 pkg/DEBIAN/postinst pkg/DEBIAN/prerm pkg/usr/bin/iiot-agent \
 && mkdir -p pkg/etc/iiot/trust pkg/etc/iiot/certs pkg/etc/iiot/local pkg/opt/iiot pkg/var/lib/iiot/agent \
 && mkdir /deb && dpkg-deb --root-owner-group --build pkg /deb/iiot-agent_${VERSION}_amd64.deb \
 && dpkg-deb --info /deb/iiot-agent_${VERSION}_amd64.deb && dpkg-deb --contents /deb/iiot-agent_${VERSION}_amd64.deb

FROM scratch AS deb-export
COPY --from=deb /deb/ /
