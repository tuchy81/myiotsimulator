// Package render 는 스펙 02 §6.4 의 렌더링이다: render/.env, render/connectors/{deviceId}.yaml, 신뢰 키 복사.
package render

import (
	"bytes"
	"fmt"
	"os"
	"path/filepath"
	"strconv"
	"strings"

	"gopkg.in/yaml.v3"

	"github.com/myiot/iiot-agent/internal/config"
	"github.com/myiot/iiot-agent/internal/edgeconfig"
)

// EnvKeys 는 .env 에 쓸 수 있는 키 전부다 (스펙 00 §9, BundleSpec.ENV_KEYS). 엣지 ID 는 넣지 않는다.
var EnvKeys = []string{"IIOT_REGISTRY", "IIOT_BROKER_URL", "COMPOSE_PROFILES", "IIOT_JOURNAL_RETAIN_HOURS",
	"IIOT_JOURNAL_REPLAY_FACTOR", "IIOT_JOURNAL_REWIND_SECONDS", "IIOT_CONTRACT_VER"}

type Input struct {
	Registry    string
	ContractVer string
	Config      *edgeconfig.EdgeConfig
}

// Env 는 .env 내용을 만든다. 키 순서는 EnvKeys 와 같다.
func Env(in Input) []byte {
	c := in.Config
	vals := map[string]string{
		"IIOT_REGISTRY":               in.Registry,
		"IIOT_BROKER_URL":             c.BrokerURL,
		"COMPOSE_PROFILES":            strings.Join(c.Profiles, ","),
		"IIOT_JOURNAL_RETAIN_HOURS":   strconv.Itoa(c.Journal.Retain()),
		"IIOT_JOURNAL_REPLAY_FACTOR":  strconv.Itoa(c.Journal.Replay()),
		"IIOT_JOURNAL_REWIND_SECONDS": strconv.Itoa(c.Journal.Rewind()),
		"IIOT_CONTRACT_VER":           in.ContractVer,
	}
	var b bytes.Buffer
	for _, k := range EnvKeys {
		fmt.Fprintf(&b, "%s=%s\n", k, vals[k])
	}
	return b.Bytes()
}

// Connectors 는 장치마다 파일 1개의 내용을 만든다. edge-config.yaml 의 devices[] 항목을 그대로 쓴다.
func Connectors(c *edgeconfig.EdgeConfig) (map[string][]byte, error) {
	out := map[string][]byte{}
	for i, d := range c.Devices {
		var data []byte
		var err error
		if i < len(c.DeviceNodes) {
			var b bytes.Buffer
			enc := yaml.NewEncoder(&b)
			enc.SetIndent(2)
			err = enc.Encode(c.DeviceNodes[i])
			enc.Close()
			data = b.Bytes()
		} else {
			data, err = yaml.Marshal(d)
		}
		if err != nil {
			return nil, err
		}
		out[d.DeviceID+".yaml"] = data
	}
	return out, nil
}

// Render 는 releaseDir/render 를 만든다. 커넥터 파일 집합이나 내용이 바뀌었으면 changed=true.
// 파일마다 임시 파일에 쓰고 이름을 바꾼다. 없어진 장치의 파일은 지운다.
func Render(releaseDir string, in Input) (changed bool, err error) {
	rd := filepath.Join(releaseDir, "render")
	cd := filepath.Join(rd, "connectors")
	if err := os.MkdirAll(cd, 0o755); err != nil {
		return false, err
	}
	files, err := Connectors(in.Config)
	if err != nil {
		return false, err
	}
	for name, data := range files {
		p := filepath.Join(cd, name)
		old, rerr := os.ReadFile(p)
		if rerr == nil && bytes.Equal(old, data) {
			continue
		}
		changed = true
		if err := config.WriteFileAtomic(p, data, 0o644); err != nil {
			return changed, err
		}
	}
	entries, err := os.ReadDir(cd)
	if err != nil {
		return changed, err
	}
	for _, e := range entries {
		if _, ok := files[e.Name()]; !ok {
			changed = true
			if err := os.RemoveAll(filepath.Join(cd, e.Name())); err != nil {
				return changed, err
			}
		}
	}
	if err := config.WriteFileAtomic(filepath.Join(rd, ".env"), Env(in), 0o644); err != nil {
		return changed, err
	}
	return changed, nil
}

// SyncTrust 는 번들 trust/ 의 cmd-sign-*.pub 를 trustDir 로 복사하고 번들에 없는 cmd-sign-*.pub 는 지운다.
// cosign.pub, ca-roots.pem 같은 골든 이미지 앵커는 건드리지 않는다 (번들이 자기 검증 키를 바꾸지 못하게 한다).
func SyncTrust(bundleTrustDir, trustDir string) error {
	if err := os.MkdirAll(trustDir, 0o755); err != nil {
		return err
	}
	want := map[string]bool{}
	entries, err := os.ReadDir(bundleTrustDir)
	if err != nil && !os.IsNotExist(err) {
		return err
	}
	for _, e := range entries {
		if e.IsDir() || !isCmdKey(e.Name()) {
			continue
		}
		data, err := os.ReadFile(filepath.Join(bundleTrustDir, e.Name()))
		if err != nil {
			return err
		}
		want[e.Name()] = true
		dst := filepath.Join(trustDir, e.Name())
		if old, err := os.ReadFile(dst); err == nil && bytes.Equal(old, data) {
			continue
		}
		if err := config.WriteFileAtomic(dst, data, 0o644); err != nil {
			return err
		}
	}
	have, err := os.ReadDir(trustDir)
	if err != nil {
		return err
	}
	for _, e := range have {
		if isCmdKey(e.Name()) && !want[e.Name()] {
			if err := os.Remove(filepath.Join(trustDir, e.Name())); err != nil {
				return err
			}
		}
	}
	return nil
}

func isCmdKey(name string) bool {
	return strings.HasPrefix(name, "cmd-sign-") && strings.HasSuffix(name, ".pub")
}
