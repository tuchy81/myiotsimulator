#!/usr/bin/env python3
"""시험용: bundlectl push-driver와 같은 형식(INTERFACES §1.1)으로 드라이버 팩을 registry:2에 올리고 서명한다."""
import base64, hashlib, io, json, subprocess, sys, tarfile, tempfile, urllib.request

reg, name, version, key, ring = sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4], (sys.argv[5] if len(sys.argv) > 5 else "")
repo = f"iiot/edge-driver/{name}"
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

yaml = f"""apiVersion: iiot/v1
kind: EdgeDriver
name: {name}
version: {version}
spiVersion: "1"
minHostVer: 2.0.0
maker: e2e
mode: poll
capabilities: [read]
egress:
  - {{ proto: tcp, port: 2004 }}
resources: {{ cpus: "0.5", memory: 512m }}
native: false
review: {{ id: DRV-E2E-1, level: read }}
""".encode()
bio = io.BytesIO()
with tarfile.open(fileobj=bio, mode="w:gz") as t:
    for n, c in (("driver.yaml", yaml), (f"lib/{name}-driver-{version}.jar", b"PK\x03\x04")):
        ti = tarfile.TarInfo(n); ti.size = len(c); t.addfile(ti, io.BytesIO(c))
tgz = bio.getvalue()
empty = b"{}"
d = manifest(version, {"schemaVersion": 2, "mediaType": "application/vnd.oci.image.manifest.v1+json",
                       "artifactType": "application/vnd.iiot.edge.driver.v1",
                       "config": {"mediaType": "application/vnd.oci.empty.v1+json", **blob(empty)},
                       "layers": [{"mediaType": "application/vnd.iiot.edge.driver.layer.v1.tar+gzip", **blob(tgz),
                                   "annotations": {"org.opencontainers.image.title": "driver.tar.gz"}}]})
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
