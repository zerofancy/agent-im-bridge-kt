"""Metadata-only authentication and fixed Web launch contract."""
import contextlib
import io
import json
from pathlib import Path
import sys
import types
import unittest
from unittest.mock import patch

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import launcher


class LauncherAuthenticationTest(unittest.TestCase):
    def setUp(self):
        self.environment = {
            "DSH_HOME": "/isolated/dev/backend/deepseek",
            "DSH_AGENTS_HOME": "/isolated/dev/backend/deepseek/agents",
            "BRIDGE_DEEPSEEK_NODE": "/absolute/node",
            "BRIDGE_DEEPSEEK_SANDBOX_MODE": "danger-full-access",
            "BRIDGE_DEEPSEEK_PROVIDER": "openai-codex",
            "BRIDGE_DEEPSEEK_MODEL": "gpt-6.1-sol",
        }

    def test_caller_api_keys_and_node_injection_do_not_join_subscription_environment(self):
        incoming = {**self.environment, "OPENAI_API_KEY": "unrelated",
                    "NODE_OPTIONS": "unrelated", "DEEPSEEK_API_KEY": "unrelated"}
        result = launcher.controlled_environment(incoming)
        self.assertEqual(result["BRIDGE_DEEPSEEK_PROVIDER"], "openai-codex")
        self.assertEqual(result["BRIDGE_DEEPSEEK_MODEL"], "gpt-6.1-sol")
        for key in ("OPENAI_API_KEY", "DEEPSEEK_API_KEY", "NODE_OPTIONS"):
            self.assertNotIn(key, result)

    def test_login_uses_only_owned_web_overlay_and_loopback(self):
        deepseek = {**self.environment, "BRIDGE_DEEPSEEK_PROVIDER": "deepseek-official",
                    "BRIDGE_DEEPSEEK_MODEL": "deepseek-v4-flash"}
        with patch.object(launcher, "resolve_cli", return_value=(Path("/snapshot/cli.js"), None)), \
                patch.object(launcher, "controlled_environment", return_value=deepseek), \
                patch.object(launcher, "node_path", return_value=Path("/absolute/node")), \
                patch.object(launcher, "validate_profiles") as validate, \
                patch.object(launcher.os, "execve") as execute:
            launcher.main(["--bridge-login"])
        validate.assert_called_once_with(Path(self.environment["DSH_HOME"]), "web")
        command, arguments, environment = execute.call_args.args
        self.assertEqual(command, "/absolute/node")
        self.assertEqual(arguments[:4], ["/absolute/node", "/snapshot/cli.js", "--profile", "web"])
        self.assertEqual(arguments[4], "--patch")
        self.assertEqual(Path(arguments[5]).name, "auth.patch.yml")
        self.assertEqual(arguments[6:], ["--host", "127.0.0.1", "--port", "0"])
        self.assertEqual(environment, deepseek)

    def test_oauth_status_preserves_only_public_record_metadata(self):
        response = types.SimpleNamespace(returncode=0, stdout=json.dumps({
            "configured": True, "writable": True, "kind": "grant", "payload": "must not escape",
        }))
        output = io.StringIO()
        with patch.object(launcher, "resolve_cli", return_value=(Path("/snapshot/cli.js"), None)), \
                patch.object(launcher, "controlled_environment", return_value=self.environment), \
                patch.object(launcher, "node_path", return_value=Path("/absolute/node")), \
                patch.object(launcher, "validate_profiles"), \
                patch.object(launcher.subprocess, "run", return_value=response) as run, \
                contextlib.redirect_stdout(output):
            result = launcher.main(["--bridge-auth-status"])
        self.assertEqual(result, 0)
        self.assertEqual(json.loads(output.getvalue()), {"configured": True, "writable": True, "kind": "grant"})
        self.assertEqual(run.call_args.kwargs["cwd"], Path.cwd())

    def test_login_can_leave_browser_opening_to_the_foreground_controller(self):
        with patch.object(launcher, "resolve_cli", return_value=(Path("/snapshot/cli.js"), None)), \
                patch.object(launcher, "controlled_environment", return_value=self.environment), \
                patch.object(launcher, "node_path", return_value=Path("/absolute/node")), \
                patch.object(launcher, "validate_profiles"), \
                patch.object(launcher.os, "execve") as execute:
            launcher.main(["--bridge-login", "--no-open"])
        self.assertEqual(execute.call_args.args[1][-1], "--no-open")
        self.assertEqual(Path(execute.call_args.args[1][1]).name, "oauth-login.mjs")

    def test_oauth_check_uses_authorization_helper_without_opening_web(self):
        with patch.object(launcher, "resolve_cli", return_value=(Path("/snapshot/cli.js"), None)), \
                patch.object(launcher, "controlled_environment", return_value=self.environment), \
                patch.object(launcher, "node_path", return_value=Path("/absolute/node")), \
                patch.object(launcher, "validate_profiles") as validate, \
                patch.object(launcher.os, "execve") as execute:
            launcher.main(["--bridge-login", "--check"])
        validate.assert_called_once_with(Path(self.environment["DSH_HOME"]), "acp")
        self.assertEqual(Path(execute.call_args.args[1][1]).name, "oauth-login.mjs")
        self.assertEqual(execute.call_args.args[1][2:], ["--check"])

    def test_native_codex_is_explicit_and_does_not_inherit_desktop_home(self):
        incoming = {**self.environment, "CODEX_HOME": "/unrelated/desktop",
                    "BRIDGE_DEEPSEEK_CODEX_ENABLED": "1",
                    "BRIDGE_DEEPSEEK_CODEX_HOME": "/isolated/dev/backend/codex",
                    "BRIDGE_DEEPSEEK_CODEX_MODEL": "gpt-6.1-sol"}
        result = launcher.controlled_environment(incoming)
        self.assertEqual(result["BRIDGE_DEEPSEEK_CODEX_ENABLED"], "1")
        self.assertEqual(result["BRIDGE_DEEPSEEK_CODEX_HOME"], "/isolated/dev/backend/codex")
        self.assertEqual(result["BRIDGE_DEEPSEEK_CODEX_MODEL"], "gpt-6.1-sol")
        self.assertNotIn("CODEX_HOME", result)
        for mode in ("read-only", "workspace-write"):
            restricted = launcher.controlled_environment({**incoming, "BRIDGE_DEEPSEEK_SANDBOX_MODE": mode})
            self.assertEqual(restricted["BRIDGE_DEEPSEEK_CODEX_ENABLED"], "0")
            self.assertNotIn("BRIDGE_DEEPSEEK_CODEX_HOME", restricted)

    def test_credentials_path_defaults_to_system_dsh_store_and_accepts_explicit_override(self):
        defaulted = launcher.controlled_environment(self.environment)
        self.assertEqual(
            defaulted["BRIDGE_DEEPSEEK_CREDENTIALS_PATH"],
            str((Path.home() / ".dsh" / ".credentials.yaml").resolve()),
        )
        overridden = launcher.controlled_environment({
            **self.environment,
            "BRIDGE_DEEPSEEK_CREDENTIALS_PATH": "/custom/.credentials.yaml",
        })
        self.assertEqual(overridden["BRIDGE_DEEPSEEK_CREDENTIALS_PATH"], "/custom/.credentials.yaml")
        with self.assertRaisesRegex(launcher.LaunchError, "EXPLICIT_PATH_REQUIRED"):
            launcher.controlled_environment({
                **self.environment,
                "BRIDGE_DEEPSEEK_CREDENTIALS_PATH": "relative/.credentials.yaml",
            })

    def test_pi_ai_providers_keep_configured_and_existing_session_providers_registered(self):
        import tempfile
        with tempfile.TemporaryDirectory() as directory:
            credentials = Path(directory) / ".credentials.yaml"
            credentials.write_text("refs:\n  XIAOMI_API_KEY: placeholder\nrecords:\n  llm-pi-ai/openai-codex:\n    kind: grant\n")
            xiaomi = launcher.controlled_environment({
                **self.environment,
                "BRIDGE_DEEPSEEK_PROVIDER": "xiaomi",
                "BRIDGE_DEEPSEEK_MODEL": "mimo-v2.6-flash",
                "BRIDGE_DEEPSEEK_CREDENTIALS_PATH": str(credentials),
            })
            self.assertEqual(
                json.loads(xiaomi["BRIDGE_DEEPSEEK_PI_AI_PROVIDERS"]),
                {"openai-codex": {}, "xiaomi": {}},
            )
            official = launcher.controlled_environment({
                **self.environment,
                "BRIDGE_DEEPSEEK_PROVIDER": "deepseek-official",
                "BRIDGE_DEEPSEEK_MODEL": "deepseek-v4-flash",
                "BRIDGE_DEEPSEEK_CREDENTIALS_PATH": str(credentials),
            })
            self.assertEqual(
                json.loads(official["BRIDGE_DEEPSEEK_PI_AI_PROVIDERS"]),
                {"openai-codex": {}, "xiaomi": {}},
            )

    def test_explicit_pi_ai_provider_profiles_extend_catalog_routes(self):
        import tempfile
        profile = {
            "api": "openai-completions",
            "apiKeyEnv": "ARKCLI_CUSTOM_API_KEY",
            "baseURL": "http://127.0.0.1:18322/v1",
            "displayName": "Ark Agent Plan",
            "models": [{"id": "coze-2.2-turbo", "contextWindow": 1048576}],
        }
        with tempfile.TemporaryDirectory() as directory:
            credentials = Path(directory) / ".credentials.yaml"
            credentials.write_text("refs:\n  ARKCLI_CUSTOM_API_KEY: placeholder\n")
            result = launcher.controlled_environment({
                **self.environment,
                "BRIDGE_DEEPSEEK_PROVIDER": "arkcli-agent-plan",
                "BRIDGE_DEEPSEEK_MODEL": "coze-2.2-turbo",
                "BRIDGE_DEEPSEEK_CREDENTIALS_PATH": str(credentials),
                "BRIDGE_DEEPSEEK_PI_AI_PROVIDERS_CONFIG": json.dumps({
                    "arkcli-agent-plan": profile,
                }),
            })
        self.assertEqual(
            json.loads(result["BRIDGE_DEEPSEEK_PI_AI_PROVIDERS"]),
            {"arkcli-agent-plan": profile, "openai-codex": {}},
        )
        self.assertNotIn("BRIDGE_DEEPSEEK_PI_AI_PROVIDERS_CONFIG", result)

    def test_invalid_pi_ai_provider_profiles_are_rejected(self):
        import tempfile
        valid = {
            "api": "openai-completions",
            "baseURL": "http://127.0.0.1:18322/v1",
            "models": [{"id": "coze-2.2-turbo"}],
        }
        invalid = [
            "not-json",
            "[]",
            json.dumps({"Bad_ID": valid}),
            json.dumps({"arkcli-agent-plan": []}),
            json.dumps({"arkcli-agent-plan": {"apiKeyEnv": "bad-ref"}}),
            json.dumps({"arkcli-agent-plan": {"baseURL": "bad\nurl"}}),
            json.dumps({"arkcli-agent-plan": {"models": []}}),
            json.dumps({"arkcli-agent-plan": {"models": [{}]}}),
            json.dumps({"arkcli-agent-plan": {"headers": {"Bad Name": "value"}}}),
            json.dumps({**{"arkcli-agent-plan": valid}, "bad key": {}}),
        ]
        with tempfile.TemporaryDirectory() as directory:
            credentials = Path(directory) / ".credentials.yaml"
            credentials.write_text("")
            for raw in invalid:
                with self.subTest(raw=raw):
                    with self.assertRaisesRegex(launcher.LaunchError, "PROVIDER_PROFILES_INVALID"):
                        launcher.controlled_environment({
                            **self.environment,
                            "BRIDGE_DEEPSEEK_PROVIDER": "arkcli-agent-plan",
                            "BRIDGE_DEEPSEEK_CREDENTIALS_PATH": str(credentials),
                            "BRIDGE_DEEPSEEK_PI_AI_PROVIDERS_CONFIG": raw,
                        })

    def test_native_codex_rejects_missing_ambiguous_or_overlapping_settings(self):
        enabled = {**self.environment, "BRIDGE_DEEPSEEK_CODEX_ENABLED": "1",
                   "BRIDGE_DEEPSEEK_CODEX_HOME": "/isolated/dev/backend/codex"}
        shared_codex = launcher.controlled_environment({
            **enabled,
            "BRIDGE_DEEPSEEK_CODEX_HOME": str(Path.home() / ".codex"),
        })
        self.assertEqual(shared_codex["BRIDGE_DEEPSEEK_CODEX_HOME"], str((Path.home() / ".codex").resolve()))
        for invalid in (
            {"BRIDGE_DEEPSEEK_CODEX_ENABLED": "true"},
            {"BRIDGE_DEEPSEEK_CODEX_HOME": "relative"},
            {"BRIDGE_DEEPSEEK_CODEX_HOME": self.environment["DSH_HOME"]},
            {"BRIDGE_DEEPSEEK_CODEX_MODEL": "bad\nmodel"},
        ):
            with self.subTest(keys=list(invalid)):
                with self.assertRaisesRegex(launcher.LaunchError, "CODEX_CONFIGURATION_INVALID"):
                    launcher.controlled_environment({**enabled, **invalid})
        with self.assertRaisesRegex(launcher.LaunchError, "CODEX_CONFIGURATION_INVALID"):
            launcher.controlled_environment({**self.environment, "BRIDGE_DEEPSEEK_CODEX_ENABLED": "1"})


if __name__ == "__main__":
    unittest.main()
