#!/usr/bin/env python3
"""
Assemble compact, ABI-specific DeepSeek Harness mobile runtime bundle.

Consumes the self-contained, esbuild-split `dsh-mobile-prebuilt-v<CORE_VERSION>.tar.zst`
published by `salmanbappi/deepseek-harness` CI, injects ABI-specific native `pty.node`
binaries and `dsh_boot.mjs`, and packages the final `.tar.zst` / `.tar.gz` for the APK.
"""
import argparse
import json
import os
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import urllib.request

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
PROJECT_ROOT = os.path.dirname(SCRIPT_DIR)
ARCHIVES_DIR = os.path.join(PROJECT_ROOT, "archives")

SHARP_MOBILE_PACKAGES = [
    ("sharp", "https://registry.npmjs.org/sharp/-/sharp-0.35.5.tgz"),
    ("@img/sharp-wasm32", "https://registry.npmjs.org/@img/sharp-wasm32/-/sharp-wasm32-0.35.5.tgz"),
    ("@emnapi/runtime", "https://registry.npmjs.org/@emnapi/runtime/-/runtime-1.11.3.tgz"),
    ("@img/colour", "https://registry.npmjs.org/@img/colour/-/colour-1.1.0.tgz"),
    ("detect-libc", "https://registry.npmjs.org/detect-libc/-/detect-libc-2.1.2.tgz"),
    ("semver", "https://registry.npmjs.org/semver/-/semver-7.8.6.tgz"),
]


def ensure_sharp_mobile_runtime(work_dir: str) -> None:
    """Ensure sharp JS wrapper and its wasm32/pure-JS deps exist in node_modules/."""
    root_nm = os.path.join(work_dir, "node_modules")
    missing = [
        (name, url)
        for name, url in SHARP_MOBILE_PACKAGES
        if not os.path.isfile(os.path.join(root_nm, name, "package.json"))
    ]
    if not missing:
        print("[OK] sharp wasm32 runtime and wrapper dependencies already present.")
        return
    print(f"[*] 3b. Installing missing sharp mobile package(s): {', '.join(n for n, _ in missing)}...")
    for name, url in missing:
        dest = os.path.join(root_nm, name)
        os.makedirs(os.path.dirname(dest), exist_ok=True)
        with tempfile.TemporaryDirectory(prefix="dsh_sharp_") as tmp:
            tgz = os.path.join(tmp, "pkg.tgz")
            req = urllib.request.Request(url, headers={"User-Agent": "DeepSeek-App-Builder/1.0"})
            with urllib.request.urlopen(req, timeout=60) as resp, open(tgz, "wb") as out:
                shutil.copyfileobj(resp, out)
            with tarfile.open(tgz, "r:gz") as tf:
                if hasattr(tarfile, "data_filter"):
                    tf.extractall(path=tmp, filter="data")
                else:
                    tf.extractall(path=tmp)
            pkg_src = os.path.join(tmp, "package")
            if os.path.exists(dest):
                shutil.rmtree(dest)
            shutil.copytree(pkg_src, dest)
    print("[OK] Installed sharp mobile runtime packages.")


def patch_missing_client_version(work_dir: str, core_version: str) -> None:
    """Backfill DSH_CLIENT_VERSION in shipped client bundles built without it."""
    target = os.path.join(work_dir, "packages", "client", "ui-settings-account", "lib", "client.js")
    if not os.path.isfile(target):
        return
    with open(target, "r", encoding="utf-8") as f:
        src = f.read()
    pattern = re.compile(r"(?:\(\s*\{\s*\}\s*\)|\{\s*\}|process\.env)\s*\.\s*DSH_CLIENT_VERSION\b")
    patched, count = pattern.subn(json.dumps(core_version), src)
    if count > 0:
        with open(target, "w", encoding="utf-8") as f:
            f.write(patched)
        print(f"[OK] Backfilled DSH_CLIENT_VERSION={core_version!r} in ui-settings-account/lib/client.js ({count} site(s)).")
    else:
        print("[OK] DSH_CLIENT_VERSION already defined in ui-settings-account/lib/client.js.")


def read_core_version() -> str:
    app_env = os.path.join(PROJECT_ROOT, "config", "app.env")
    if os.path.isfile(app_env):
        with open(app_env, "r", encoding="utf-8") as f:
            for line in f:
                line = line.strip()
                if line.startswith("CORE_VERSION="):
                    return line.split("=", 1)[1].strip()
    return "0.4.0-rc.1"


def run(cmd, cwd=None, check=True):
    print(f"[*] Running: {' '.join(cmd) if isinstance(cmd, list) else cmd}")
    res = subprocess.run(cmd, cwd=cwd, shell=isinstance(cmd, str), check=check)
    return res.returncode == 0


def normalize_arch(arch: str) -> str:
    val = (arch or "universal").strip().lower()
    if val in ("universal", "all", "fat"):
        return "universal"
    if val in ("arm64-v8a", "arm64", "aarch64", "v8a", "r8a"):
        return "arm64-v8a"
    if val in ("armeabi-v7a", "armeabi", "arm", "v7a", "7a"):
        return "armeabi-v7a"
    raise ValueError(f"Unsupported arch: {arch}")


def assemble_bundle(out_archive: str, target_arch: str = "universal", core_version: str | None = None):
    target_arch = normalize_arch(target_arch)
    core_version = (core_version or read_core_version()).lstrip("v")
    tag = f"v{core_version}"

    os.makedirs(ARCHIVES_DIR, exist_ok=True)
    work_dir = os.path.join(ARCHIVES_DIR, "bundle_staging")
    if os.path.exists(work_dir):
        shutil.rmtree(work_dir)
    os.makedirs(work_dir, exist_ok=True)

    prebuilt_name = f"dsh-mobile-prebuilt-{tag}.tar.zst"
    prebuilt_url = f"https://github.com/salmanbappi/deepseek-harness/releases/download/{tag}/{prebuilt_name}"
    prebuilt_cache = os.path.join(ARCHIVES_DIR, prebuilt_name)

    if not os.path.isfile(prebuilt_cache):
        print(f"[*] 1. Downloading self-contained mobile prebuilt from {prebuilt_url}...")
        run(f'curl -fsSL -o "{prebuilt_cache}" "{prebuilt_url}"')
    else:
        print(f"[*] 1. Using cached mobile prebuilt: {prebuilt_cache}")

    print(f"[*] 2. Extracting {prebuilt_name} into staging directory...")
    run(f'zstd -d -c "{prebuilt_cache}" | tar -xf - -C "{work_dir}"')

    print(f"[*] 3. Injecting native pty.node binaries (arch={target_arch})...")
    allowed_prebuilds = []
    if target_arch in ("universal", "arm64-v8a"):
        allowed_prebuilds.append("android-arm64")
    if target_arch in ("universal", "armeabi-v7a"):
        allowed_prebuilds.append("android-arm")

    pty_roots = [
        os.path.join(work_dir, "node_modules", "node-pty"),
        os.path.join(work_dir, "packages", "subprocess", "subprocess-local", "node_modules", "node-pty"),
    ]
    for pty_root in pty_roots:
        if not os.path.isdir(pty_root):
            continue
        pb_dir = os.path.join(pty_root, "prebuilds")
        shutil.rmtree(pb_dir, ignore_errors=True)
        shutil.rmtree(os.path.join(pty_root, "build", "Release"), ignore_errors=True)

        injected = []
        for abi_dir in allowed_prebuilds:
            pty_source = os.path.join(PROJECT_ROOT, "vendor", "native", abi_dir, "pty.node")
            if os.path.isfile(pty_source):
                dst_pb = os.path.join(pb_dir, abi_dir)
                os.makedirs(dst_pb, exist_ok=True)
                shutil.copy2(pty_source, os.path.join(dst_pb, "pty.node"))
                injected.append((abi_dir, pty_source))

        # Populate build/Release/pty.node only for single-arch bundles so 64-bit never shadows 32-bit.
        if len(injected) == 1:
            build_rel = os.path.join(pty_root, "build", "Release")
            os.makedirs(build_rel, exist_ok=True)
            shutil.copy2(injected[0][1], os.path.join(build_rel, "pty.node"))

    print(f"[OK] Injected pty.node for {', '.join(allowed_prebuilds)}.")

    ensure_sharp_mobile_runtime(work_dir)
    patch_missing_client_version(work_dir, core_version)

    boot_wrapper = os.path.join(SCRIPT_DIR, "dsh_boot.mjs")
    cli_lib = os.path.join(work_dir, "apps", "cli", "lib")
    if os.path.isfile(boot_wrapper) and os.path.isdir(cli_lib):
        shutil.copy2(boot_wrapper, os.path.join(cli_lib, "dsh_boot.mjs"))
        print("[OK] Staged dsh_boot.mjs launcher wrapper.")

    print(f"[*] 4. Packaging final runtime archive -> {out_archive}...")
    os.makedirs(os.path.dirname(os.path.abspath(out_archive)), exist_ok=True)
    if os.path.exists(out_archive):
        os.remove(out_archive)

    if out_archive.endswith((".tar.zst", ".tzst")):
        run(f'tar -cf - -C "{work_dir}" . | zstd -19 -T0 -q -o "{out_archive}"')
    else:
        run(["tar", "-czf", out_archive, "-C", work_dir, "."])

    size_mb = os.path.getsize(out_archive) / (1024 * 1024)
    print("=" * 60)
    print(f"[OK] RUNTIME ARCHIVE CREATED: {out_archive} ({size_mb:.2f} MB)")
    print("=" * 60)

    shutil.rmtree(work_dir, ignore_errors=True)
    return True


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="Assemble ABI-specific DeepSeek Harness runtime bundle.")
    parser.add_argument("out_archive", nargs="?", default=None, help="Output .tar.zst or .tar.gz path")
    parser.add_argument("--arch", default=os.environ.get("TARGET_ARCH", "universal"))
    parser.add_argument("--version", default=None, help="Override CORE_VERSION from config/app.env")
    cli_args = parser.parse_args()

    ver = (cli_args.version or read_core_version()).lstrip("v")
    arch = normalize_arch(cli_args.arch)
    default_out = os.path.join(ARCHIVES_DIR, f"dsh-mobile-prebuilt-v{ver}-{arch}.tar.zst")
    assemble_bundle(cli_args.out_archive or default_out, arch, ver)
