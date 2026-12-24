"""Controlled DeepSeek launch, with no implicit downloads or user plugin layers.

The dsh CLI itself is resolved from the host installation (PATH or an explicit
absolute path); only the Bridge control wrapper, patches and helper plugins are
shipped inside the release snapshot.
"""
from __future__ import annotations

import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys

MODES = {"read-only", "workspace-write", "danger-full-access"}
PROVIDER_ROUTE = re.compile(r"^[a-z0-9][a-z0-9-]{0,127}$")
CREDENTIAL_REF = re.compile(r"^[A-Za-z_][A-Za-z0-9_]*$")
MAX_PROVIDER_PROFILES = 32
MAX_PROVIDER_PROFILE_BYTES = 64 * 1024
SYSTEM_ENV = {
    "PATH", "HOME", "USER", "LOGNAME", "SHELL", "LANG", "TERM", "DISPLAY",
    "WAYLAND_DISPLAY", "XDG_RUNTIME_DIR", "DBUS_SESSION_BUS_ADDRESS", "XAUTHORITY",
    "SYSTEMROOT", "WINDIR", "USERPROFILE", "LOCALAPPDATA", "APPDATA", "TMP", "TEMP", "TMPDIR",
    "HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY", "NO_PROXY", "http_proxy", "https_proxy",
    "all_proxy", "no_proxy", "SSL_CERT_FILE", "SSL_CERT_DIR",
}


class LaunchError(Exception):
    pass


def read_json(path: Path):
    try:
        value = json.loads(path.read_text(encoding="utf-8"))
        if not isinstance(value, dict):
            raise ValueError("expected object")
        return value
    except (OSError, ValueError) as error:
        raise LaunchError("BRIDGE_DEEPSEEK_MANIFEST_UNREADABLE") from error


def _package_root(script: Path) -> Path | None:
    """Locate the installed npm package root that owns the dsh entry script."""
    candidate = script.parent
    while candidate != candidate.parent:
        if (candidate / "package.json").is_file():
            return candidate
        candidate = candidate.parent
    return None


def resolve_cli(env: dict) -> tuple[Path, Path | None]:
    """Resolve the host-installed dsh CLI; no pinned version or manifest check."""
    raw = env.get("BRIDGE_DEEPSEEK_CLI") or shutil.which("dsh") or ""
    candidate = Path(raw)
    if not raw or not candidate.is_absolute() or not candidate.is_file() \
            or not os.access(candidate, os.X_OK):
        raise LaunchError("BRIDGE_DEEPSEEK_CLI_MISSING")
    cli = candidate.resolve()
    return cli, _package_root(cli)


def node_path(env: dict) -> Path:
    raw = env.get("BRIDGE_DEEPSEEK_NODE", "")
    path = Path(raw)
    if not raw or not path.is_absolute() or not path.is_file() or not os.access(path, os.X_OK):
        raise LaunchError("BRIDGE_DEEPSEEK_NODE_REQUIRED")
    try:
        output = subprocess.run([str(path), "--version"], cwd=Path.cwd(), env=env, text=True,
                                capture_output=True, timeout=10, check=True).stdout.strip()
    except (OSError, subprocess.SubprocessError) as error:
        raise LaunchError("BRIDGE_DEEPSEEK_NODE_UNAVAILABLE") from error
    match = re.fullmatch(r"v(\d+)\.(\d+)\.(\d+)", output)
    if match is None or tuple(map(int, match.groups())) < (24, 9, 0):
        raise LaunchError("BRIDGE_DEEPSEEK_NODE_TOO_OLD")
    return path.resolve()


def empty_patch(path: Path) -> None:
    if path.exists() or path.is_symlink():
        if path.is_symlink() or not path.is_file():
            raise LaunchError("BRIDGE_DEEPSEEK_CUSTOM_PROFILE_REJECTED")
        content = "\n".join(line.split("#", 1)[0] for line in path.read_text(encoding="utf-8").splitlines())
        if content.strip() != "[]":
            raise LaunchError("BRIDGE_DEEPSEEK_CUSTOM_PROFILE_REJECTED")


def validate_profiles(home: Path, profile: str) -> None:
    empty_patch(home / "cordis.patch.yml")
    profiles = home / "profiles"
    directory = profiles / profile
    if profiles.is_symlink() or directory.is_symlink():
        raise LaunchError("BRIDGE_DEEPSEEK_CUSTOM_PROFILE_REJECTED")
    for path in (profiles / "node_modules", directory / "node_modules", directory / "compatibility.json"):
        if path.exists() or path.is_symlink():
            raise LaunchError("BRIDGE_DEEPSEEK_CUSTOM_PROFILE_REJECTED")
    empty_patch(directory / "cordis.patch.yml")
    manifest_path = directory / "package.json"
    if manifest_path.exists() or manifest_path.is_symlink():
        manifest = read_json(manifest_path)
        expected = ["@deepseek-ai/dsh-base", f"@deepseek-ai/dsh-{profile}-app"]
        if manifest_path.is_symlink() or manifest.get("dependencies", {}) != {} \
                or manifest.get("devDependencies", {}) != {} \
                or manifest.get("peerDependencies", {}) != {} \
                or manifest.get("optionalDependencies", {}) != {} \
                or manifest.get("dsh") != {"profile": {"bundles": expected}}:
            raise LaunchError("BRIDGE_DEEPSEEK_CUSTOM_PROFILE_REJECTED")


def _invalid_provider_profiles() -> LaunchError:
    return LaunchError("BRIDGE_DEEPSEEK_PROVIDER_PROFILES_INVALID")


def _validate_provider_profile(profile) -> None:
    if not isinstance(profile, dict):
        raise _invalid_provider_profiles()
    api = profile.get("api")
    if api is not None and (
        not isinstance(api, str) or not api or len(api) > 64 or any(ord(c) < 32 for c in api)
    ):
        raise _invalid_provider_profiles()
    base_url = profile.get("baseURL")
    if base_url is not None and (
        not isinstance(base_url, str) or not base_url or len(base_url) > 2048
        or any(ord(c) < 32 or ord(c) == 127 for c in base_url)
    ):
        raise _invalid_provider_profiles()
    api_key_env = profile.get("apiKeyEnv")
    if api_key_env is not None and (
        not isinstance(api_key_env, str) or CREDENTIAL_REF.fullmatch(api_key_env) is None
    ):
        raise _invalid_provider_profiles()
    display_name = profile.get("displayName")
    if display_name is not None and (
        not isinstance(display_name, str) or len(display_name) > 256
        or any(ord(c) < 32 for c in display_name)
    ):
        raise _invalid_provider_profiles()
    headers = profile.get("headers")
    if headers is not None:
        if not isinstance(headers, dict) or len(headers) > 64:
            raise _invalid_provider_profiles()
        for name, value in headers.items():
            if (
                not isinstance(name, str) or not name or len(name) > 128
                or any(ord(c) < 33 or ord(c) > 126 for c in name)
                or not isinstance(value, str) or len(value) > 4096
                or any((ord(c) < 32 and c != "\t") or ord(c) == 127 for c in value)
            ):
                raise _invalid_provider_profiles()
    models = profile.get("models")
    if models is not None:
        if not isinstance(models, list) or not models or len(models) > 256:
            raise _invalid_provider_profiles()
        for model in models:
            if not isinstance(model, dict):
                raise _invalid_provider_profiles()
            model_id = model.get("id")
            if (
                not isinstance(model_id, str) or not model_id or len(model_id) > 256
                or any(ord(c) < 32 or ord(c) == 127 for c in model_id)
            ):
                raise _invalid_provider_profiles()


def configured_provider_profiles(raw) -> dict[str, dict]:
    if raw is None or raw == "":
        return {}
    if not isinstance(raw, str) or len(raw.encode("utf-8")) > MAX_PROVIDER_PROFILE_BYTES:
        raise _invalid_provider_profiles()
    try:
        value = json.loads(raw)
    except ValueError as error:
        raise _invalid_provider_profiles() from error
    if not isinstance(value, dict) or len(value) > MAX_PROVIDER_PROFILES:
        raise _invalid_provider_profiles()
    profiles: dict[str, dict] = {}
    for provider, profile in value.items():
        if not isinstance(provider, str) or PROVIDER_ROUTE.fullmatch(provider) is None:
            raise _invalid_provider_profiles()
        _validate_provider_profile(profile)
        profiles[provider] = profile
    return profiles


def pi_ai_providers(provider: str, credentials_path: Path) -> dict[str, dict]:
    providers: dict[str, dict] = {}
    if provider not in {"deepseek-official", "deepseek-account"}:
        providers[provider] = {}
    providers.setdefault("openai-codex", {})
    try:
        text = credentials_path.read_text(encoding="utf-8")
    except OSError:
        text = ""
    for match in re.finditer(r"^\s*llm-pi-ai/([a-z0-9][a-z0-9-]*)\s*:", text, re.MULTILINE):
        providers.setdefault(match.group(1), {})
    if re.search(r"^\s*XIAOMI_API_KEY\s*:", text, re.MULTILINE):
        providers.setdefault("xiaomi", {})
    return providers


def controlled_environment(original: dict) -> dict:
    env = {key: value for key, value in original.items() if key in SYSTEM_ENV or key.startswith("LC_")}
    for key in ("DSH_HOME", "DSH_AGENTS_HOME", "BRIDGE_DEEPSEEK_NODE"):
        raw = original.get(key, "")
        if not raw or not Path(raw).is_absolute():
            raise LaunchError("BRIDGE_DEEPSEEK_EXPLICIT_PATH_REQUIRED")
        env[key] = str(Path(raw).resolve())
    credentials_raw = original.get("BRIDGE_DEEPSEEK_CREDENTIALS_PATH")
    if credentials_raw is not None:
        if not credentials_raw or not Path(credentials_raw).is_absolute():
            raise LaunchError("BRIDGE_DEEPSEEK_EXPLICIT_PATH_REQUIRED")
        env["BRIDGE_DEEPSEEK_CREDENTIALS_PATH"] = str(Path(credentials_raw).resolve())
    else:
        env["BRIDGE_DEEPSEEK_CREDENTIALS_PATH"] = str((Path.home() / ".dsh" / ".credentials.yaml").resolve())
    mode = original.get("BRIDGE_DEEPSEEK_SANDBOX_MODE", "read-only")
    if mode not in MODES:
        raise LaunchError("BRIDGE_DEEPSEEK_INVALID_SANDBOX_MODE")
    env["BRIDGE_DEEPSEEK_SANDBOX_MODE"] = mode
    for key, default in (("BRIDGE_DEEPSEEK_PROVIDER", "deepseek-official"),
                         ("BRIDGE_DEEPSEEK_MODEL", "deepseek-v4-flash")):
        value = original.get(key, default)
        if not value or len(value) > 256 or any(ord(character) < 32 for character in value):
            raise LaunchError("BRIDGE_DEEPSEEK_INVALID_MODEL_ROUTE")
        env[key] = value
    providers = pi_ai_providers(
        env["BRIDGE_DEEPSEEK_PROVIDER"], Path(env["BRIDGE_DEEPSEEK_CREDENTIALS_PATH"])
    )
    providers.update(
        configured_provider_profiles(original.get("BRIDGE_DEEPSEEK_PI_AI_PROVIDERS_CONFIG"))
    )
    env["BRIDGE_DEEPSEEK_PI_AI_PROVIDERS"] = json.dumps(providers, sort_keys=True)
    codex_enabled = original.get("BRIDGE_DEEPSEEK_CODEX_ENABLED", "0")
    if codex_enabled not in {"0", "1"}:
        raise LaunchError("BRIDGE_DEEPSEEK_CODEX_CONFIGURATION_INVALID")
    codex_model = original.get("BRIDGE_DEEPSEEK_CODEX_MODEL", "gpt-6-astra")
    if not codex_model or len(codex_model) > 256 or any(ord(character) < 32 for character in codex_model):
        raise LaunchError("BRIDGE_DEEPSEEK_CODEX_CONFIGURATION_INVALID")
    enabled = codex_enabled == "1" and mode == "danger-full-access"
    env["BRIDGE_DEEPSEEK_CODEX_ENABLED"] = "1" if enabled else "0"
    env["BRIDGE_DEEPSEEK_CODEX_MODEL"] = codex_model
    if enabled:
        raw = original.get("BRIDGE_DEEPSEEK_CODEX_HOME", "")
        if not raw or not Path(raw).is_absolute():
            raise LaunchError("BRIDGE_DEEPSEEK_CODEX_CONFIGURATION_INVALID")
        codex_home = Path(raw).resolve()
        peers = [Path(env["DSH_HOME"]), Path(env["DSH_AGENTS_HOME"]), Path.cwd().resolve()]
        if any(codex_home == peer or codex_home in peer.parents or peer in codex_home.parents for peer in peers):
            raise LaunchError("BRIDGE_DEEPSEEK_CODEX_CONFIGURATION_INVALID")
        env["BRIDGE_DEEPSEEK_CODEX_HOME"] = str(codex_home)
    env["DSH_PERMISSION_MODE"] = mode
    env["DSH_TELEMETRY_DISABLED"] = "1"
    return env


def main(arguments=None) -> int:
    args = list(sys.argv[1:] if arguments is None else arguments)
    try:
        base = Path(__file__).resolve().parent
        env = controlled_environment(os.environ)
        node = node_path(env)
        cli, package_root = resolve_cli(os.environ)
        if package_root is not None:
            env["BRIDGE_DEEPSEEK_PACKAGE_ROOT"] = str(package_root)
        if (Path.cwd() / ".env").exists() or (Path.cwd() / ".env").is_symlink():
            raise LaunchError("BRIDGE_DEEPSEEK_LAUNCH_DOTENV_REJECTED")
        home = Path(env["DSH_HOME"])
        if args == ["--version"]:
            os.execve(str(node), [str(node), str(cli), "--version"], env)
            return 1
        if args == ["--bridge-auth-status"]:
            validate_profiles(home, "acp")
            result = subprocess.run([str(node), str(base / "auth-status.mjs")], cwd=Path.cwd(), env=env,
                                    text=True, capture_output=True, timeout=15)
            if result.returncode != 0:
                raise LaunchError("BRIDGE_DEEPSEEK_AUTH_CONFIGURATION_INVALID")
            info = json.loads(result.stdout)
            if not isinstance(info.get("configured"), bool) or not isinstance(info.get("writable"), bool):
                raise LaunchError("BRIDGE_DEEPSEEK_AUTH_STATUS_INVALID")
            if "kind" in info and info["kind"] not in {"api-key", "grant"}:
                raise LaunchError("BRIDGE_DEEPSEEK_AUTH_STATUS_INVALID")
            print(json.dumps({key: info[key] for key in ("configured", "source", "writable", "kind") if key in info}))
            return 0
        if args in (["--bridge-login"], ["--bridge-login", "--no-open"], ["--bridge-login", "--check"]):
            if env["BRIDGE_DEEPSEEK_PROVIDER"] == "openai-codex":
                validate_profiles(home, "acp")
                os.execve(str(node), [str(node), str(base / "oauth-login.mjs"), *args[1:]], env)
                return 1
            if "--check" in args:
                raise LaunchError("BRIDGE_DEEPSEEK_UNSUPPORTED_ARGUMENTS")
            validate_profiles(home, "web")
            launch = ["--profile", "web", "--patch", str(base / "auth.patch.yml"),
                      "--host", "127.0.0.1", "--port", "0"]
            if "--no-open" in args:
                launch.append("--no-open")
        elif args == ["--profile", "acp"]:
            validate_profiles(home, "acp")
            launch = ["--profile", "acp", "--patch", str(base / "bridge.patch.yml")]
        else:
            raise LaunchError("BRIDGE_DEEPSEEK_UNSUPPORTED_ARGUMENTS")
        os.execve(str(node), [str(node), str(cli), *launch], env)
    except (LaunchError, OSError, ValueError, subprocess.SubprocessError) as error:
        code = str(error) if isinstance(error, LaunchError) else "BRIDGE_DEEPSEEK_LAUNCH_FAILED"
        print(code, file=sys.stderr)
        return 1
    return 1
