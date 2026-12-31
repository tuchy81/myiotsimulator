#!/bin/bash
# 명령 링크 팩 포장 도구 (B16-4 SDK). Gradle을 쓰지 않는 제작 조직용. 결과는 cmdlink-pack.gradle.kts와 같은 형식이다 (INTERFACES-v2.3 §3).
#   cmdlink-sdk/pack.sh --manifest cmdlink.yaml --lib <jar 디렉터리> --schema connector.schema.json [--sbom f] [--out cmdlink.tar.gz]
# lib 디렉터리에는 링크 jar와 의존 jar를 모두 둔다. SPI jar(iiot-cmdlink-spi-*.jar)는 넣지 않는다 (C04가 준다).
# 스키마는 필수다 (D-4). 프로파일 검사·핸드셰이크 5종은 cmdlink-tck, 게시 검사는 bundlectl push-cmdlink가 한다.
# 서명·게시는 플랫폼 조직 CI가 한다: bundlectl push-cmdlink --file cmdlink.tar.gz --registry … --key driver-sign.key (D-7)
set -euo pipefail
manifest="" lib="" schema="" sbom="" out="cmdlink.tar.gz"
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
[ -f "$manifest" ] && [ -d "$lib" ] && [ -f "$schema" ] || { echo "usage: pack.sh --manifest cmdlink.yaml --lib <dir> --schema connector.schema.json [--sbom f] [--out cmdlink.tar.gz]" >&2; exit 2; }
grep -Eq '^apiVersion:[[:space:]]*iiot/v2' "$manifest" || { echo "cmdlink.yaml apiVersion must be iiot/v2" >&2; exit 1; }
grep -Eq '^kind:[[:space:]]*EdgeCommandLink' "$manifest" || { echo "cmdlink.yaml kind must be EdgeCommandLink" >&2; exit 1; }
grep -Eq '^spiVersion:[[:space:]]*"?1"?' "$manifest" || { echo "cmdlink.yaml spiVersion must be \"1\"" >&2; exit 1; }
grep -Eq 'reviewers:[[:space:]]*([2-9]|[1-9][0-9])' "$manifest" || { echo "cmdlink.yaml review.reviewers must be >= 2" >&2; exit 1; }
name="$(sed -n 's/^name:[[:space:]]*//p' "$manifest" | tr -d '"' | head -1)"
ver="$(sed -n 's/^version:[[:space:]]*//p' "$manifest" | tr -d '"' | head -1)"
echo "$name" | grep -Eq '^[a-z][a-z0-9]{1,15}$' || { echo "cmdlink.yaml name invalid: $name" >&2; exit 1; }
grep -Eq '^native:[[:space:]]*true' "$manifest" && { echo "native: true is not allowed" >&2; exit 1; }
ls "$lib"/*.jar >/dev/null 2>&1 || { echo "no jar in $lib" >&2; exit 1; }
if ls "$lib"/iiot-cmdlink-spi-*.jar >/dev/null 2>&1; then echo "remove iiot-cmdlink-spi jar from lib (provided by C04)" >&2; exit 1; fi
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/lib" "$work/schema"
cp "$manifest" "$work/cmdlink.yaml"
cp "$lib"/*.jar "$work/lib/"
cp "$schema" "$work/schema/connector.schema.json"
if [ -n "$sbom" ]; then
  cp "$sbom" "$work/sbom.cdx.json"
else
  {
    printf '{\n  "bomFormat":"CycloneDX","specVersion":"1.5","version":1,\n'
    printf '  "metadata":{"component":{"type":"application","name":"iiot-edge-cmdlink-%s","version":"%s"}},\n  "components":[\n' "$name" "$ver"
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
# 항목 이름에 ./ 를 붙이지 않는다 (루트에 cmdlink.yaml)
(cd "$work" && tar --sort=name --owner=0 --group=0 --numeric-owner --mtime='2000-01-01 00:00Z' -czf "$out" $(ls))
echo "packed $name@$ver → $out"
(cd "$work" && find . -type f | sort)
