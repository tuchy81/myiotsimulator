#!/bin/bash
# 드라이버 팩 포장 도구 (B05 SDK). Gradle을 쓰지 않는 제작 조직용. 결과는 driver-pack.gradle.kts와 같은 형식이다 (INTERFACES §1.1).
#   driver-sdk/pack.sh --manifest driver.yaml --lib <jar 디렉터리> --schema connector.schema.json [--out driver.tar.gz]
# 스키마는 필수다 (B16-2, D-4: 없으면 게시·적용 거부). 프로파일 검사는 driver-tck와 bundlectl push-driver가 한다.
# lib 디렉터리에는 드라이버 jar와 의존 jar를 모두 둔다. SPI jar(iiot-collector-spi-*.jar)는 넣지 않는다 (호스트가 준다).
# sbom.cdx.json은 jar 이름과 SHA-256만 담은 간단한 목록이다. 실제 검수용 SBOM이 있으면 --sbom으로 넘긴다.
# 서명·게시는 플랫폼 조직 CI가 한다: bundlectl push-driver --file driver.tar.gz --registry … --key driver-sign.key
set -euo pipefail
manifest="" lib="" schema="" sbom="" out="driver.tar.gz"
while [ $# -gt 0 ]; do
  case "$1" in
    --manifest) manifest="$2"; shift 2 ;;
    --lib) lib="$2"; shift 2 ;;
    --schema) schema="$2"; shift 2 ;;
    --sbom) sbom="$2"; shift 2 ;;
    --out) out="$2"; shift 2 ;;
    *) echo "unknown option $1" >&2; exit 2 ;;
  esac
done
[ -f "$manifest" ] && [ -d "$lib" ] && [ -f "$schema" ] || { echo "usage: pack.sh --manifest driver.yaml --lib <dir> --schema connector.schema.json [--sbom f] [--out driver.tar.gz]" >&2; exit 2; }
grep -Eq '^apiVersion:[[:space:]]*iiot/v2' "$manifest" || { echo "driver.yaml apiVersion must be iiot/v2 (contract 2.0)" >&2; exit 1; }
grep -Eq '^spiVersion:[[:space:]]*"?2"?' "$manifest" || { echo "driver.yaml spiVersion must be \"2\"" >&2; exit 1; }
grep -Eq '^capabilities:' "$manifest" && { echo "capabilities is removed in iiot/v2 (collector drivers are read-only)" >&2; exit 1; }
name="$(sed -n 's/^name:[[:space:]]*//p' "$manifest" | tr -d '"' | head -1)"
ver="$(sed -n 's/^version:[[:space:]]*//p' "$manifest" | tr -d '"' | head -1)"
echo "$name" | grep -Eq '^[a-z][a-z0-9]{1,15}$' || { echo "driver.yaml name invalid: $name" >&2; exit 1; }
grep -Eq '^native:[[:space:]]*true' "$manifest" && { echo "native: true is not allowed" >&2; exit 1; }
ls "$lib"/*.jar >/dev/null 2>&1 || { echo "no jar in $lib" >&2; exit 1; }
if ls "$lib"/iiot-collector-spi-*.jar >/dev/null 2>&1; then echo "remove iiot-collector-spi jar from lib (provided by host)" >&2; exit 1; fi
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/lib"
cp "$manifest" "$work/driver.yaml"
cp "$lib"/*.jar "$work/lib/"
mkdir -p "$work/schema"; cp "$schema" "$work/schema/connector.schema.json"
if [ -n "$sbom" ]; then
  cp "$sbom" "$work/sbom.cdx.json"
else
  {
    printf '{\n  "bomFormat":"CycloneDX","specVersion":"1.5","version":1,\n'
    printf '  "metadata":{"component":{"type":"application","name":"iiot-edge-driver-%s","version":"%s"}},\n  "components":[\n' "$name" "$ver"
    first=1
    for j in $(cd "$work/lib" && ls *.jar | sort); do
      sum="$(sha256sum "$work/lib/$j" | cut -d' ' -f1)"
      [ $first -eq 1 ] || printf ',\n'
      first=0
      printf '    {"type":"library","name":"%s","hashes":[{"alg":"SHA-256","content":"%s"}],"properties":[{"name":"iiot:file","value":"lib/%s"}]}' "${j%.jar}" "$sum" "$j"
    done
    printf '\n  ]\n}\n'
  } > "$work/sbom.cdx.json"
fi
out="$(cd "$(dirname "$out")" && pwd)/$(basename "$out")"
# 항목 이름에 ./ 를 붙이지 않는다 (루트에 driver.yaml)
(cd "$work" && tar --sort=name --owner=0 --group=0 --numeric-owner --mtime='2000-01-01 00:00Z' -czf "$out" $(ls))
echo "packed $name@$ver → $out"
(cd "$work" && find . -type f | sort)
