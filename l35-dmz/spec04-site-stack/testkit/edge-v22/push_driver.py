#!/usr/bin/env python3
"""시험용: bundlectl push-driver·push-cmdlink와 같은 형식(INTERFACES-v2.3 §1·§3, 계약 2.0)으로 팩을 registry:2에 올리고 서명한다.

  push_driver.py REGISTRY NAME VERSION KEY|- [RING] [--kind driver|cmdlink] [--no-schema] [--as-other-kind] [--reviewers N]

  --kind cmdlink   명령 링크 팩 (iiot/edge-cmdlink/NAME, cmdlink.yaml, 명령 링크 미디어 타입). 서명 키는 드라이버 서명 키 (D-7)
  --no-schema      schema/connector.schema.json을 넣지 않는다 (D-4 거부 시험)
  --as-other-kind  저장소는 --kind대로, 내용(파일·kind·미디어 타입)은 반대 종류로 (종류·저장소 불일치 시험)
"""
import argparse, base64, hashlib, io, json, subprocess, sys, tarfile, tempfile, urllib.request

ap = argparse.ArgumentParser()
ap.add_argument("reg"); ap.add_argument("name"); ap.add_argument("version"); ap.add_argument("key"); ap.add_argument("ring", nargs="?", default="")
ap.add_argument("--kind", choices=["driver", "cmdlink"], default="driver")
ap.add_argument("--no-schema", action="store_true"); ap.add_argument("--as-other-kind", action="store_true")
ap.add_argument("--reviewers", type=int, default=0)
a = ap.parse_args()
reg, name, version, key, ring = a.reg, a.name, a.version, a.key, a.ring
repo = f"iiot/edge-{a.kind}/{name}"
content = a.kind if not a.as_other_kind else ("cmdlink" if a.kind == "driver" else "driver")
ref_host = "harbor.p03.local:5000"

def dg(b): return "sha256:" + hashlib.sha256(b).hexdigest()

def req(method, url, data=None, headers=None):
    r = urllib.request.Request(url, data=data, method=method, headers=headers or {})
    try:
        with urllib.request.urlopen(r) as resp: return resp.status, dict(resp.headers), resp.read()
    except urllib.error.HTTPError as e: return e.code, dict(e.headers), e.read()

def blob(b):
    d = dg(b)
    st, h, _ = req("POST", f"{reg}/v2/{repo}/blobs/uploads/")
    loc = h["Location"]; loc = (reg + loc) if loc.startswith("/") else loc
    st, _, body = req("PUT", loc + ("&" if "?" in loc else "?") + "digest=" + d, b, {"Content-Type": "application/octet-stream"})
    assert st == 201, (st, body)
    return {"digest": d, "size": len(b)}

def manifest(tag, m):
    b = json.dumps(m).encode()
    st, _, body = req("PUT", f"{reg}/v2/{repo}/manifests/{tag}", b, {"Content-Type": "application/vnd.oci.image.manifest.v1+json"})
    assert st == 201, (st, body)
    return dg(b)

# 시험용 스키마 (커넥터 스키마 프로파일 v1). 드라이버: 장치 1대, 명령 링크: {endpoint, base, params}
DRIVER_SCHEMA = {
    "type": "object", "required": ["endpoint", "tags"],
    "properties": {
        "endpoint": {"type": "string", "pattern": "^[^:/]+:[0-9]+$", "description": "host:port"},
        "params": {"type": "object", "additionalProperties": False,
                   "properties": {"unitId": {"type": "integer", "minimum": 1, "maximum": 247}, "mode": {"enum": ["fast", "safe"]}}},
        "tags": {"type": "array", "minItems": 1,
                 "items": {"type": "object", "required": ["addr"], "properties": {"addr": {"type": "string", "pattern": "^%[A-Z]+[0-9]+$"}}}}}}
LINK_SCHEMA = {
    "type": "object", "required": ["base"],
    "properties": {"base": {"type": "string", "pattern": "^%DW[0-9]+$", "description": "명령 영역 시작 주소"},
                   "params": {"type": "object", "additionalProperties": False,
                              "properties": {"ackTimeoutMs": {"type": "integer", "minimum": 100}}}}}
if content == "driver":
    fname, schema = "driver.yaml", DRIVER_SCHEMA
    yaml = f"""apiVersion: iiot/v2
kind: EdgeDriver
name: {name}
version: {version}
spiVersion: "2"
minHostVer: 3.0.0
maker: e2e
mode: poll
egress:
  - {{ proto: tcp, port: 2004 }}
resources: {{ cpus: "0.5", memory: 512m }}
native: false
review: {{ id: DRV-E2E-1, reviewers: {a.reviewers or 1} }}
""".encode()
    artifact, layer = "application/vnd.iiot.edge.driver.v1", "application/vnd.iiot.edge.driver.layer.v1.tar+gzip"
else:
    fname, schema = "cmdlink.yaml", LINK_SCHEMA
    yaml = f"""apiVersion: iiot/v2
kind: EdgeCommandLink
name: {name}
version: {version}
spiVersion: "1"
minCmdVer: 3.0.0
maker: e2e
egress:
  - {{ proto: tcp, port: 2004 }}
native: false
review: {{ id: LNK-E2E-1, reviewers: {a.reviewers or 2} }}
""".encode()
    artifact, layer = "application/vnd.iiot.edge.cmdlink.v1", "application/vnd.iiot.edge.cmdlink.layer.v1.tar+gzip"
files = [(fname, yaml), (f"lib/{name}-{content}-{version}.jar", b"PK\x03\x04")]
if not a.no_schema:
    files.append(("schema/connector.schema.json", json.dumps(schema, ensure_ascii=False).encode()))
bio = io.BytesIO()
with tarfile.open(fileobj=bio, mode="w:gz") as t:
    for n, c in files:
        ti = tarfile.TarInfo(n); ti.size = len(c); t.addfile(ti, io.BytesIO(c))
tgz = bio.getvalue()
empty = b"{}"
d = manifest(version, {"schemaVersion": 2, "mediaType": "application/vnd.oci.image.manifest.v1+json",
                       "artifactType": artifact,
                       "config": {"mediaType": "application/vnd.oci.empty.v1+json", **blob(empty)},
                       "layers": [{"mediaType": layer, **blob(tgz),
                                   "annotations": {"org.opencontainers.image.title": content + ".tar.gz"}}]})
if ring:
    st, _, mb = req("GET", f"{reg}/v2/{repo}/manifests/{version}", headers={"Accept": "application/vnd.oci.image.manifest.v1+json"})
    req("PUT", f"{reg}/v2/{repo}/manifests/{ring}", mb, {"Content-Type": "application/vnd.oci.image.manifest.v1+json"})
if key != "-":
    payload = ('{"critical":{"identity":{"docker-reference":"' + ref_host + '/' + repo + '"},"image":{"docker-manifest-digest":"' + d
               + '"},"type":"cosign container image signature"},"optional":null}').encode()
    with tempfile.NamedTemporaryFile() as f:
        f.write(payload); f.flush()
        sig = subprocess.run(["openssl", "dgst", "-sha256", "-sign", key, f.name], check=True, capture_output=True).stdout
    cfg = b'{"architecture":"","os":"","config":{},"rootfs":{"type":"layers","diff_ids":[]}}'
    manifest(d.replace(":", "-") + ".sig", {"schemaVersion": 2, "mediaType": "application/vnd.oci.image.manifest.v1+json",
             "config": {"mediaType": "application/vnd.oci.image.config.v1+json", **blob(cfg)},
             "layers": [{"mediaType": "application/vnd.dev.cosign.simplesigning.v1+json", **blob(payload),
                         "annotations": {"dev.cosignproject.cosign/signature": base64.b64encode(sig).decode()}}]})
print(d)
