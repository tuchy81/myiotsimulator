#!/usr/bin/env python3
"""운영 설치 거부 규칙 시험 (점검 A-04, AUDIT-2026-12-31 §5.3).

render.py와 iiot-site를 임시 디렉터리에서 돌린다 (docker는 쓰지 않는다. install/.render 는 건드리지 않는다).
실행: python3 install/tests/test_render_rules.py
"""
import os
import stat
import subprocess
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
INSTALL = os.path.dirname(HERE)
RENDER = os.path.join(INSTALL, "lib", "render.py")
TEMPLATES = os.path.join(INSTALL, "templates")
BCRYPT = "{bcrypt}$2a$10$" + "N9qo8uLOickgx2ZMRZoMyeIjZAgcfl7p92ldGxad68LJZdL17lhWy"
GOOD = {
    "EMQX_DASHBOARD_PASSWORD": "Dash-9f2c71aa04",
    "EMQX_API_SECRET": "Api-51c0e7b2d9aa",
    "CONSOLE_DB_PASSWORD": "Db-7a1e99c3f0b2",
    "CONSOLE_INTERNAL_TOKEN": "Int-2b8d44e1c7f9",
    "BRIDGE_ADMIN_TOKEN": "Brg-c3f1a07e5d26",
    "CONSOLE_USERS": f"siteadmin:{BCRYPT}:admin,kim:{BCRYPT}:operator",
}


def rd(path):
    with open(path, encoding="utf-8") as f:
        return f.read()


def wr(path, text):
    with open(path, "w", encoding="utf-8") as f:
        f.write(text)


SECRET_ENV = ("EMQX_DASHBOARD_PASSWORD", "EMQX_API_SECRET", "CONSOLE_DB_PASSWORD", "CONSOLE_INTERNAL_TOKEN", "BRIDGE_ADMIN_TOKEN", "CONSOLE_USERS")


class RenderRules(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.d = self.tmp.name
        self.out = os.path.join(self.d, "render")

    def tearDown(self):
        self.tmp.cleanup()

    def site(self, mode="pki", secrets_file=None):
        text = rd(os.path.join(INSTALL, "site.yaml")).replace("  mode: dev ", f"  mode: {mode} ")
        self.assertIn(f"  mode: {mode} ", text)
        if secrets_file:
            text += f"\nsecretsFile: {secrets_file}\n"
        path = os.path.join(self.d, "site.yaml")
        wr(path, text)
        return path

    def secrets(self, values, mode=0o600, name="site.secrets"):
        path = os.path.join(self.d, name)
        with open(path, "w", encoding="utf-8") as f:
            f.write("# 운영 비밀값\n")
            for k, v in values.items():
                f.write(f"{k}={v}\n")
        os.chmod(path, mode)
        return path

    def run_render(self, site_file, profile="prod", env=None, extra=()):
        e = {k: v for k, v in os.environ.items() if k not in SECRET_ENV}
        e.update(env or {})
        return subprocess.run([sys.executable, RENDER, site_file, TEMPLATES, self.out, f"IIOT_INSTALL_PROFILE={profile}", *extra],
                              capture_output=True, text=True, env=e)

    def reasons(self, r):
        return [line[4:] for line in r.stderr.splitlines() if line.startswith("  - ")]

    # ---- 거부 ----

    def test_prod_without_any_secret_is_refused_with_one_reason_per_item(self):
        r = self.run_render(self.site())
        self.assertEqual(2, r.returncode, r.stderr)
        rs = self.reasons(r)
        for key in SECRET_ENV:
            self.assertEqual(1, sum(x.startswith(key + ":") for x in rs), (key, rs))
        self.assertEqual(6, len(rs))
        self.assertIn("사유 6건", r.stderr)
        self.assertFalse(os.path.exists(self.out), "거부하면 아무것도 만들지 않는다")

    def test_prod_with_dev_defaults_is_refused(self):
        dev = {"EMQX_DASHBOARD_PASSWORD": "dev-emqx-admin", "EMQX_API_SECRET": "dev-emqx-secret", "CONSOLE_DB_PASSWORD": "dev-site-db",
               "CONSOLE_INTERNAL_TOKEN": "dev-internal-token", "BRIDGE_ADMIN_TOKEN": "dev-bridge-token",
               "CONSOLE_USERS": "admin:admin:admin,operator:operator:operator"}
        r = self.run_render(self.site(secrets_file=self.secrets(dev)))
        self.assertEqual(2, r.returncode, r.stderr)
        rs = self.reasons(r)
        self.assertEqual(5, sum("개발 기본값" in x for x in rs), rs)
        self.assertEqual(2, sum("개발 계정" in x for x in rs), rs)

    def test_prod_plaintext_console_user_is_refused(self):
        r = self.run_render(self.site(secrets_file=self.secrets(dict(GOOD, CONSOLE_USERS="siteadmin:S3cret-long-pw:admin"))))
        self.assertEqual(2, r.returncode)
        self.assertEqual(["CONSOLE_USERS: siteadmin 의 비밀번호가 해시가 아닙니다. {bcrypt}$2a$… 형식으로 주세요 (평문 거부)"], self.reasons(r))

    def test_prod_console_users_from_environment_only_is_refused(self):
        vals = {k: v for k, v in GOOD.items() if k != "CONSOLE_USERS"}
        r = self.run_render(self.site(secrets_file=self.secrets(vals)), env={"CONSOLE_USERS": GOOD["CONSOLE_USERS"]})
        self.assertEqual(2, r.returncode)
        rs = self.reasons(r)
        self.assertEqual(1, len(rs))
        self.assertIn("환경변수로는 받지 않습니다", rs[0])

    def test_prod_console_users_need_an_admin_and_a_known_role(self):
        r = self.run_render(self.site(secrets_file=self.secrets(dict(GOOD, CONSOLE_USERS=f"kim:{BCRYPT}:operator,lee:{BCRYPT}:root"))))
        self.assertEqual(2, r.returncode)
        rs = self.reasons(r)
        self.assertTrue(any("역할 'root'" in x for x in rs), rs)
        self.assertTrue(any("admin 역할 사용자가 하나는" in x for x in rs), rs)

    def test_prod_secrets_file_wider_than_0600_is_refused(self):
        r = self.run_render(self.site(secrets_file=self.secrets(GOOD, mode=0o644)))
        self.assertEqual(2, r.returncode)
        rs = self.reasons(r)
        self.assertTrue(rs[0].startswith("secretsFile: 권한이 0644"), rs)
        self.assertEqual(7, len(rs), "파일을 읽지 않으므로 값 6건도 없다고 나온다")

    def test_prod_missing_secrets_file_is_refused(self):
        r = self.run_render(self.site(secrets_file=os.path.join(self.d, "nope")))
        self.assertEqual(2, r.returncode)
        self.assertTrue(self.reasons(r)[0].startswith("secretsFile: 읽을 수 없습니다"))

    def test_prod_ra_mode_dev_and_stubs_are_refused(self):
        r = self.run_render(self.site(mode="dev", secrets_file=self.secrets(GOOD)), extra=("IIOT_STUBS=1",))
        self.assertEqual(2, r.returncode)
        rs = self.reasons(r)
        self.assertEqual(2, len(rs), rs)
        self.assertTrue(rs[0].startswith("ra.mode: dev"))
        self.assertTrue(rs[1].startswith("--stubs"))

    def test_prod_secret_with_quote_or_too_short_is_refused(self):
        r = self.run_render(self.site(secrets_file=self.secrets(dict(GOOD, BRIDGE_ADMIN_TOKEN="short", CONSOLE_DB_PASSWORD='has\\"quote-in-it'))))
        self.assertEqual(2, r.returncode)
        rs = self.reasons(r)
        self.assertEqual(2, len(rs), rs)

    # ---- 통과 ----

    def test_prod_with_secrets_file_renders_secrets_and_keeps_env_private(self):
        r = self.run_render(self.site(secrets_file=self.secrets(GOOD)))
        self.assertEqual(0, r.returncode, r.stderr)
        env_path = os.path.join(self.out, ".env")
        self.assertEqual(0o600, stat.S_IMODE(os.stat(env_path).st_mode))
        env = rd(env_path)
        self.assertIn("IIOT_INSTALL_PROFILE=prod\n", env)
        self.assertIn("RA_MODE=pki\n", env)
        for k in ("EMQX_API_SECRET", "CONSOLE_DB_PASSWORD", "CONSOLE_INTERNAL_TOKEN", "BRIDGE_ADMIN_TOKEN"):
            self.assertIn(f"{k}={GOOD[k]}\n", env)
        self.assertIn(f"CONSOLE_USERS='{GOOD['CONSOLE_USERS']}'\n", env, "$ 가 있는 값은 작은따옴표로 감싼다")
        self.assertNotIn("EMQX_DASHBOARD_PASSWORD", env)
        self.assertNotIn("IIOT_STUBS", env)
        emqx = rd(os.path.join(self.out, "emqx.conf"))
        self.assertIn(f'default_password = "{GOOD["EMQX_DASHBOARD_PASSWORD"]}"', emqx)
        self.assertNotIn("dev-emqx-admin", emqx)
        self.assertEqual(f"site-console:{GOOD['EMQX_API_SECRET']}:administrator\n", rd(os.path.join(self.out, "api_keys")))

    def test_prod_secrets_from_environment_and_relative_secrets_file(self):
        self.secrets({"CONSOLE_USERS": GOOD["CONSOLE_USERS"], "BRIDGE_ADMIN_TOKEN": "File-wins-0123456"}, name="s.env")
        env = {k: v for k, v in GOOD.items() if k != "CONSOLE_USERS"}
        r = self.run_render(self.site(secrets_file="s.env"), env=env)
        self.assertEqual(0, r.returncode, r.stderr)
        out = rd(os.path.join(self.out, ".env"))
        self.assertIn("BRIDGE_ADMIN_TOKEN=File-wins-0123456\n", out, "secretsFile이 환경변수보다 먼저다")
        self.assertIn(f"CONSOLE_DB_PASSWORD={GOOD['CONSOLE_DB_PASSWORD']}\n", out)

    def test_dev_render_is_unchanged(self):
        r = self.run_render(self.site(mode="dev"), profile="dev")
        self.assertEqual(0, r.returncode, r.stderr)
        env = rd(os.path.join(self.out, ".env"))
        self.assertIn("IIOT_INSTALL_PROFILE=dev\n", env)
        for k in SECRET_ENV:
            self.assertNotIn(k, env, "개발 설치는 비밀값을 .env에 쓰지 않는다 (compose의 개발 기본값)")
        self.assertIn('default_password = "dev-emqx-admin"', rd(os.path.join(self.out, "emqx.conf")))
        self.assertEqual("site-console:dev-emqx-secret:administrator\n", rd(os.path.join(self.out, "api_keys")))
        # 개발 설치는 secretsFile을 읽지 않는다
        r = self.run_render(self.site(mode="dev", secrets_file="/nonexistent"), profile="dev", env={"EMQX_API_SECRET": "from-env-secret"})
        self.assertEqual(0, r.returncode, r.stderr)
        self.assertEqual("site-console:from-env-secret:administrator\n", rd(os.path.join(self.out, "api_keys")))


class IiotSiteCli(unittest.TestCase):
    """iiot-site render (docker 없이): 종료 코드와 사유 출력이 그대로 나오는지, --dev 는 그대로 되는지."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.d = self.tmp.name
        self.pki = os.path.join(self.d, "pki")
        for f in ("ca.crt", "broker/server.crt", "broker/server.key", "est/server.crt", "est/server.key", "bridge/client.crt",
                  "site-console/client.crt", "cosign/cosign.key"):
            os.makedirs(os.path.dirname(os.path.join(self.pki, f)), exist_ok=True)
            open(os.path.join(self.pki, f), "w").close()

    def tearDown(self):
        self.tmp.cleanup()

    def cli(self, *args, mode="dev", extra_yaml=""):
        site = os.path.join(self.d, "site.yaml")
        text = rd(os.path.join(INSTALL, "site.yaml")).replace("  mode: dev ", f"  mode: {mode} ")
        text = text.replace("  kafka: { packageFile: /etc/iiot-site/bridge-conn.json }", "  kafka: { packageFile: /nonexistent/bridge-conn.json }")
        wr(site, text + extra_yaml)
        env = {k: v for k, v in os.environ.items() if k not in SECRET_ENV and k != "IIOT_SITE_SUBNET"}
        env.update(IIOT_SITE_RENDER_DIR=os.path.join(self.d, "render"), IIOT_PKI_DIR=self.pki)
        return subprocess.run(["bash", os.path.join(INSTALL, "iiot-site"), "render", "-f", site, *args], capture_output=True, text=True, env=env)

    def test_render_without_dev_exits_2_with_reasons(self):
        r = self.cli(mode="pki")
        self.assertEqual(2, r.returncode, r.stdout + r.stderr)
        self.assertIn("운영 설치를 거부합니다", r.stderr)
        self.assertEqual(6, sum(line.startswith("  - ") for line in r.stderr.splitlines()), r.stderr)
        self.assertFalse(os.path.exists(os.path.join(self.d, "render", ".env")))

    def test_stubs_without_dev_exits_2(self):
        r = self.cli("--stubs", mode="pki")
        self.assertEqual(2, r.returncode)
        self.assertIn("--stubs 는 개발 설치", r.stderr)

    def test_render_dev_works_as_before(self):
        r = self.cli("--dev", "--stubs")
        self.assertEqual(0, r.returncode, r.stdout + r.stderr)
        env = rd(os.path.join(self.d, "render", ".env"))
        self.assertIn("IIOT_INSTALL_PROFILE=dev\n", env)
        self.assertIn("COMPOSE_PROFILES=stubs\n", env)
        self.assertTrue(os.path.exists(os.path.join(self.d, "render", "conn", "bridge-conn.json")))

    def test_render_prod_with_secrets_file(self):
        sec = os.path.join(self.d, "site.secrets")
        with open(sec, "w", encoding="utf-8") as f:
            for k, v in GOOD.items():
                f.write(f"{k}={v}\n")
        os.chmod(sec, 0o600)
        r = self.cli(mode="pki", extra_yaml=f"\nsecretsFile: {sec}\n")
        self.assertEqual(0, r.returncode, r.stdout + r.stderr)
        env_path = os.path.join(self.d, "render", ".env")
        self.assertEqual(0o600, stat.S_IMODE(os.stat(env_path).st_mode))
        self.assertIn("IIOT_INSTALL_PROFILE=prod\n", rd(env_path))


if __name__ == "__main__":
    unittest.main(verbosity=2)
