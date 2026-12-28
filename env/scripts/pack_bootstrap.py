#!/usr/bin/env python3
"""Build and optimize bootstrap.tar.gz from bootstrap-aarch64.zip.

Unpacks bootstrap-aarch64.zip, strips non-essential documentation/man pages,
updates SYMLINKS.txt, applies symlinks and packs a clean bootstrap.tar.gz.
"""

import argparse
import io
import os
import re
import shutil
import struct
import subprocess
import sys
import tarfile
import tempfile
import zipfile

TRIM_PREFIXES = (
    "share/man/",
    "share/doc/",
    "share/info/",
    "libexec/installed-tests/",
)


def read_ar_members(deb_path):
    members = {}
    with open(deb_path, "rb") as f:
        magic = f.read(8)
        if magic != b"!<arch>\n":
            raise ValueError(f"Not a valid deb (ar) archive: {deb_path}")
        while True:
            hdr = f.read(60)
            if len(hdr) < 60:
                break
            name = hdr[:16].decode("ascii").strip().rstrip("/")
            size = int(hdr[48:58].decode("ascii").strip())
            data = f.read(size)
            if size % 2 == 1:
                f.read(1)
            members[name] = data
    return members


def extract_deb_into_bootstrap(deb_path, dest, trim, new_sl_lines):
    if not os.path.isfile(deb_path):
        raise FileNotFoundError(f"Extra deb file not found: {deb_path}")

    print(f"[pack_bootstrap] Ingesting extra package: {deb_path}")
    members = read_ar_members(deb_path)
    control_key = next((k for k in members if k.startswith("control.tar")), None)
    if not control_key:
        raise ValueError(f"control.tar missing in {deb_path}")

    ctrl_fields = {}
    with tarfile.open(fileobj=io.BytesIO(members[control_key]), mode="r:*") as tar:
        cf = tar.extractfile("./control" if "./control" in tar.getnames() else "control")
        for line in cf.read().decode("utf-8", errors="replace").splitlines():
            if ":" in line and not line.startswith(" "):
                k, v = line.split(":", 1)
                ctrl_fields[k.strip()] = v.strip()

    pkg_name = ctrl_fields.get("Package")
    version = ctrl_fields.get("Version")
    arch = ctrl_fields.get("Architecture", "aarch64")
    if not pkg_name or not version:
        raise ValueError(f"Invalid control fields in {deb_path}: {ctrl_fields}")

    data_key = next((k for k in members if k.startswith("data.tar")), None)
    if not data_key:
        raise ValueError(f"data.tar missing in {deb_path}")

    installed_files = []
    added_files = 0
    added_links = 0
    pruned_files = 0

    with tarfile.open(fileobj=io.BytesIO(members[data_key]), mode="r:*") as tar:
        for m in tar.getmembers():
            parts = m.name.lstrip("./").split("/")
            if "usr" not in parts:
                continue
            idx = parts.index("usr")
            rel_name = "/".join(parts[idx + 1:])
            if not rel_name:
                continue

            if trim and rel_name.startswith(TRIM_PREFIXES):
                pruned_files += 1
                continue

            target_path = os.path.normpath(os.path.join(dest, rel_name))
            if not target_path.startswith(dest + os.sep):
                continue

            if m.isdir():
                os.makedirs(target_path, exist_ok=True)
            elif m.issym():
                os.makedirs(os.path.dirname(target_path), exist_ok=True)
                if os.path.lexists(target_path):
                    os.unlink(target_path)
                os.symlink(m.linkname, target_path)
                new_sl_lines.append(f"{m.linkname}←./{rel_name}")
                installed_files.append(rel_name)
                added_links += 1
            elif m.isfile():
                os.makedirs(os.path.dirname(target_path), exist_ok=True)
                if os.path.lexists(target_path):
                    os.unlink(target_path)
                with tar.extractfile(m) as src, open(target_path, "wb") as dst:
                    shutil.copyfileobj(src, dst)
                mode = m.mode & 0o7777
                if mode:
                    os.chmod(target_path, mode)
                installed_files.append(rel_name)
                added_files += 1

    # Update var/lib/dpkg/status
    dpkg_status = os.path.join(dest, "var", "lib", "dpkg", "status")
    os.makedirs(os.path.dirname(dpkg_status), exist_ok=True)
    status_content = ""
    if os.path.isfile(dpkg_status):
        with open(dpkg_status, "r", encoding="utf-8", errors="replace") as f:
            status_content = f.read()

    new_stanza = (
        f"Package: {pkg_name}\n"
        f"Status: install ok installed\n"
        f"Priority: optional\n"
        f"Section: {ctrl_fields.get('Section', 'vcs')}\n"
        f"Installed-Size: {ctrl_fields.get('Installed-Size', '0')}\n"
        f"Maintainer: {ctrl_fields.get('Maintainer', 'Antigravity')}\n"
        f"Architecture: {arch}\n"
        f"Version: {version}\n"
        f"Depends: {ctrl_fields.get('Depends', '')}\n"
        f"Description: {ctrl_fields.get('Description', pkg_name)}"
    )
    stanzas = [s for s in status_content.strip().split("\n\n") if s.strip()]
    replaced = False
    for idx, stanza in enumerate(stanzas):
        if any(line == f"Package: {pkg_name}" for line in stanza.splitlines()):
            stanzas[idx] = new_stanza
            replaced = True
            break
    if not replaced:
        stanzas.append(new_stanza)
    with open(dpkg_status, "w", encoding="utf-8") as f:
        f.write("\n\n".join(stanzas) + "\n\n")

    # Update var/lib/pkg/installed
    pkg_installed_dir = os.path.join(dest, "var", "lib", "pkg", "installed")
    os.makedirs(pkg_installed_dir, exist_ok=True)
    meta_path = os.path.join(pkg_installed_dir, f"{pkg_name}.meta")
    with open(meta_path, "w", encoding="utf-8") as f:
        f.write(f"name={pkg_name}\nversion={version}\narch={arch}\n")

    files_path = os.path.join(pkg_installed_dir, f"{pkg_name}.files")
    with open(files_path, "w", encoding="utf-8") as f:
        f.write("\n".join(sorted(installed_files)) + "\n")

    print(f"[pack_bootstrap] Ingested {pkg_name} {version}: {added_files} files, {added_links} symlinks (pruned {pruned_files} doc files)")


TERMUX_PREFIX_RE = re.compile(r"/data/(?:data|user/[0-9]+)/[^/]+/files/usr(?=/|$)")
TERMUX_SHEBANG_RE = re.compile(r"^#!(?:/data/(?:data|user/[0-9]+)/[^/]+/files/usr)(.*)$", re.MULTILINE)
ENV_SHEBANG_RE = re.compile(r"^#![ \t]*/usr/bin/env[ \t]+([^ \t\r\n]+)([^\n]*)$", re.MULTILINE)
SCRIPT_DIRS = ("bin", "libexec", "etc", "share", "var")
ELF_DIRS = ("bin", "lib", "libexec")


def is_elf_bytes(data: bytes) -> bool:
    return len(data) >= 4 and data[:4] == b"\x7fELF"


def is_text_bytes(data: bytes) -> bool:
    if not data or is_elf_bytes(data):
        return False
    return b"\x00" not in data[:4096]


def prepatch_tree_for_package(dest: str, pkg_name: str) -> None:
    """Pre-patch ELF DT_RUNPATH strings, symlinks, and script shebangs for fixed package ID."""
    if not pkg_name or len(pkg_name) > 10:
        raise ValueError(f"Package name must be 1..10 chars for length-preserving ELF patch: {pkg_name}")
    target_prefix = f"/data/user/0/{pkg_name}/files/usr"
    padded_pkg = pkg_name.ljust(10, "/")

    t_data = b"/data/data/com.termux"
    r_data = f"/data/data/{padded_pkg}".encode("ascii")
    t_user = b"/data/user/0/com.termux"
    r_user = f"/data/user/0/{padded_pkg}".encode("ascii")

    elf_patched = 0
    for d in ELF_DIRS:
        base = os.path.join(dest, d)
        if not os.path.isdir(base):
            continue
        for root, _, files in os.walk(base):
            for fn in files:
                fp = os.path.join(root, fn)
                if os.path.islink(fp):
                    continue
                with open(fp, "rb") as f:
                    head = f.read(4)
                if not is_elf_bytes(head):
                    continue
                with open(fp, "rb") as f:
                    raw = f.read()
                updated = raw.replace(t_data, r_data).replace(t_user, r_user)
                if updated != raw:
                    st = os.stat(fp)
                    with open(fp, "wb") as f:
                        f.write(updated)
                    os.chmod(fp, st.st_mode)
                    elf_patched += 1

    text_patched = 0
    for d in SCRIPT_DIRS:
        base = os.path.join(dest, d)
        if not os.path.isdir(base):
            continue
        for root, _, files in os.walk(base):
            for fn in files:
                fp = os.path.join(root, fn)
                if os.path.islink(fp):
                    continue
                with open(fp, "rb") as f:
                    raw = f.read()
                if not is_text_bytes(raw):
                    continue
                text = raw.decode("latin1")
                if "/data/" not in text and "/usr/bin/env" not in text:
                    continue
                new_text = ENV_SHEBANG_RE.sub(lambda m: f"#!{target_prefix}/bin/env {m.group(1)}{m.group(2)}", text)
                new_text = TERMUX_PREFIX_RE.sub(target_prefix, new_text)
                if new_text != text:
                    st = os.stat(fp)
                    with open(fp, "wb") as f:
                        f.write(new_text.encode("latin1"))
                    os.chmod(fp, st.st_mode)
                    text_patched += 1

    with open(os.path.join(dest, ".dsh-prepatched"), "w", encoding="utf-8") as f:
        f.write(pkg_name + "\n")
    print(f"[pack_bootstrap] Pre-patched for {pkg_name}: {elf_patched} ELFs, {text_patched} scripts")


ANDROID_SYSTEM_LIBS = frozenset({
    "libc.so",
    "libm.so",
    "libdl.so",
    "liblog.so",
    "libandroid.so",
    "libOpenSLES.so",
    "libjnigraphics.so",
    "libmediandk.so",
    "libvulkan.so",
    "libEGL.so",
    "libGLESv2.so",
    "libGLESv3.so",
})


def _read_elf_dt_needed(path: str) -> list[str]:
    """Return DT_NEEDED library names for an ELF32 or ELF64 binary."""
    with open(path, "rb") as f:
        ehdr = f.read(64)
        if len(ehdr) < 52 or ehdr[:4] != b"\x7fELF":
            return []
        ei_class = ehdr[4]
        ei_data = ehdr[5]
        endian = "<" if ei_data == 1 else ">"
        if ei_class == 2:  # ELF64
            e_phoff, = struct.unpack(endian + "Q", ehdr[32:40])
            e_phentsize, e_phnum = struct.unpack(endian + "HH", ehdr[54:58])
            phdr_fmt = endian + "IIQQQQQQ"
        elif ei_class == 1:  # ELF32
            e_phoff, = struct.unpack(endian + "I", ehdr[28:32])
            e_phentsize, e_phnum = struct.unpack(endian + "HH", ehdr[42:46])
            phdr_fmt = endian + "IIIIIIII"
        else:
            return []

        loads = []
        dyn_off = dyn_size = None
        f.seek(e_phoff)
        for _ in range(e_phnum):
            ph = f.read(e_phentsize)
            if len(ph) < struct.calcsize(phdr_fmt):
                break
            fields = struct.unpack(phdr_fmt, ph[:struct.calcsize(phdr_fmt)])
            if ei_class == 2:
                p_type, _p_flags, p_offset, p_vaddr, _p_paddr, p_filesz, _p_memsz, _p_align = fields
            else:
                p_type, p_offset, p_vaddr, _p_paddr, p_filesz, _p_memsz, _p_flags, _p_align = fields
            if p_type == 1:  # PT_LOAD
                loads.append((p_vaddr, p_filesz, p_offset))
            elif p_type == 2:  # PT_DYNAMIC
                dyn_off, dyn_size = p_offset, p_filesz

        if dyn_off is None or not dyn_size:
            return []

        f.seek(dyn_off)
        dyn_raw = f.read(dyn_size)
        entry_fmt = endian + ("qQ" if ei_class == 2 else "iI")
        entry_sz = struct.calcsize(entry_fmt)

        needed_offsets = []
        strtab_vaddr = None
        strsz = 0
        for off in range(0, len(dyn_raw) - entry_sz + 1, entry_sz):
            d_tag, d_val = struct.unpack(entry_fmt, dyn_raw[off:off + entry_sz])
            if d_tag == 0:  # DT_NULL
                break
            elif d_tag == 1:  # DT_NEEDED
                needed_offsets.append(d_val)
            elif d_tag == 5:  # DT_STRTAB
                strtab_vaddr = d_val
            elif d_tag == 10:  # DT_STRSZ
                strsz = d_val

        if strtab_vaddr is None or not strsz or not needed_offsets:
            return []

        strtab_off = None
        for p_vaddr, p_filesz, p_offset in loads:
            if p_vaddr <= strtab_vaddr < p_vaddr + p_filesz:
                strtab_off = strtab_vaddr - p_vaddr + p_offset
                break
        if strtab_off is None:
            return []

        f.seek(strtab_off)
        strtab = f.read(strsz)
        libs = []
        for noff in needed_offsets:
            if 0 <= noff < len(strtab):
                end = strtab.find(b"\x00", noff)
                if end == -1:
                    end = len(strtab)
                libs.append(strtab[noff:end].decode("utf-8", errors="replace"))
        return libs


def verify_bootstrap_elf_deps(dest: str) -> None:
    """Verify all DT_NEEDED shared libraries for critical binaries exist in dest/lib."""
    lib_dir = os.path.join(dest, "lib")
    available: dict[str, str] = {}
    if os.path.isdir(lib_dir):
        for entry in os.listdir(lib_dir):
            available[entry] = os.path.join(lib_dir, entry)

    roots = ["bin/node", "bin/git", "bin/rg", "bin/sqlite3", "bin/bash", "bin/curl"]
    queue: list[tuple[str, str]] = []
    for rel in roots:
        p = os.path.join(dest, rel)
        if os.path.isfile(p):
            queue.append((rel, p))

    checked: set[str] = set()
    missing: list[str] = []
    while queue:
        label, path = queue.pop(0)
        if label in checked:
            continue
        checked.add(label)
        for lib_name in _read_elf_dt_needed(path):
            if lib_name in ANDROID_SYSTEM_LIBS:
                continue
            if lib_name not in available:
                missing.append(f"{label} -> {lib_name}")
            elif lib_name not in checked:
                queue.append((f"lib/{lib_name}", available[lib_name]))

    if missing:
        raise RuntimeError(
            "Bootstrap ELF dependency audit failed! Missing shared libraries in usr/lib:\n  - "
            + "\n  - ".join(missing)
        )
    print(f"[pack_bootstrap] ELF dependency audit passed ({len(checked)} binaries/libs verified)")


def extract_pnpm_into_bootstrap(pnpm_tgz: str, dest: str) -> None:
    """Install a pure-JS pnpm npm tarball into lib/node_modules/pnpm with bin/pnpm and bin/pnpx wrappers."""
    if not os.path.isfile(pnpm_tgz):
        raise FileNotFoundError(f"pnpm tarball not found: {pnpm_tgz}")

    print(f"[pack_bootstrap] Installing pnpm from: {pnpm_tgz}")
    target_root = os.path.realpath(os.path.join(dest, "lib", "node_modules", "pnpm"))
    if os.path.exists(target_root):
        shutil.rmtree(target_root)
    os.makedirs(target_root, exist_ok=True)

    added_files = 0
    with tarfile.open(pnpm_tgz, "r:*") as tar:
        for m in tar.getmembers():
            parts = m.name.lstrip("./").split("/")
            if not parts or parts[0] != "package" or len(parts) < 2:
                continue
            rel_parts = parts[1:]
            if any(p in ("", ".", "..") for p in rel_parts):
                continue
            rel_name = "/".join(rel_parts)
            target_path = os.path.realpath(os.path.join(target_root, rel_name))
            if not target_path.startswith(target_root + os.sep):
                raise ValueError(f"Unsafe path in pnpm tarball: {m.name}")
            if m.isdir():
                os.makedirs(target_path, exist_ok=True)
            elif m.isfile():
                os.makedirs(os.path.dirname(target_path), exist_ok=True)
                with tar.extractfile(m) as src, open(target_path, "wb") as dst:
                    shutil.copyfileobj(src, dst)
                mode = m.mode & 0o7777
                if mode:
                    os.chmod(target_path, mode)
                added_files += 1
            else:
                raise ValueError(f"Unsupported entry type in pnpm tarball: {m.name}")

    bin_dir = os.path.join(dest, "bin")
    os.makedirs(bin_dir, exist_ok=True)
    for cmd_name, entry_rel in (("pnpm", "bin/pnpm.mjs"), ("pnpx", "bin/pnpx.mjs")):
        entry_path = os.path.join(target_root, entry_rel)
        if not os.path.isfile(entry_path):
            raise FileNotFoundError(f"Expected pnpm entrypoint missing: {entry_path}")
        wrapper_path = os.path.join(bin_dir, cmd_name)
        if os.path.lexists(wrapper_path):
            os.unlink(wrapper_path)
        wrapper = (
            "#!/data/data/com.termux/files/usr/bin/sh\n"
            'BIN_DIR="$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)"\n'
            f'exec "$BIN_DIR/node" "$BIN_DIR/../lib/node_modules/pnpm/{entry_rel}" "$@"\n'
        )
        with open(wrapper_path, "w", encoding="utf-8") as f:
            f.write(wrapper)
        os.chmod(wrapper_path, 0o755)

    print(f"[pack_bootstrap] Installed pnpm ({added_files} files) with bin/pnpm and bin/pnpx wrappers")


def pack_bootstrap(zip_path, out_tar_gz, trim=True, extra_debs=None, prepatch_pkg=None, pnpm_tgz=None):
    if not os.path.isfile(zip_path):
        raise FileNotFoundError(f"Input zip not found: {zip_path}")

    tmp = tempfile.mkdtemp(prefix="bootstrap_build_")
    try:
        dest = os.path.abspath(tmp)
        total_files = 0
        pruned_files = 0
        pruned_bytes = 0

        with zipfile.ZipFile(zip_path, "r") as z:
            sl_raw = z.read("SYMLINKS.txt").decode("utf-8", errors="replace")

            for info in z.infolist():
                name = info.filename.lstrip("./")
                if not name or name.endswith("/"):
                    continue
                if name == "SYMLINKS.txt":
                    continue

                total_files += 1
                if trim and name.startswith(TRIM_PREFIXES):
                    pruned_files += 1
                    pruned_bytes += info.file_size
                    continue

                target_file = os.path.normpath(os.path.join(dest, name))
                if not target_file.startswith(dest + os.sep):
                    continue

                os.makedirs(os.path.dirname(target_file), exist_ok=True)
                with z.open(info) as src, open(target_file, "wb") as dst:
                    shutil.copyfileobj(src, dst)

                mode = (info.external_attr >> 16) & 0o7777
                if mode:
                    os.chmod(target_file, mode)

        # Process symlinks
        new_sl_lines = []
        total_links = 0
        pruned_links = 0

        for line in sl_raw.splitlines():
            if "←" not in line:
                continue
            target, link_name = line.split("←", 1)
            rel_name = link_name.lstrip("./")
            total_links += 1

            if trim and rel_name.startswith(TRIM_PREFIXES):
                pruned_links += 1
                continue

            link_path = os.path.normpath(os.path.join(dest, rel_name))
            if not link_path.startswith(dest + os.sep):
                continue

            os.makedirs(os.path.dirname(link_path), exist_ok=True)
            if os.path.lexists(link_path):
                os.unlink(link_path)
            os.symlink(target, link_path)
            new_sl_lines.append(f"{target}←{link_name}")

        # Ingest extra deb packages if provided
        if extra_debs:
            for deb in extra_debs:
                extract_deb_into_bootstrap(deb, dest, trim, new_sl_lines)

        # Install architecture-independent pure-JS pnpm if provided
        if pnpm_tgz:
            extract_pnpm_into_bootstrap(pnpm_tgz, dest)

        # Patch bin/bash hardcoded termux profile paths
        bash_bin = os.path.join(dest, "bin", "bash")
        if os.path.isfile(bash_bin):
            with open(bash_bin, "rb") as f:
                bdata = bytearray(f.read())
            t1 = b"/data/data/com.termux/files/usr/etc/profile\0"
            r1 = b"/etc/profile\0" + b"\0" * (len(t1) - len(b"/etc/profile\0"))
            t2 = b"/data/data/com.termux/files/usr/etc/bash.bashrc\0"
            r2 = b"/etc/bash.bashrc\0" + b"\0" * (len(t2) - len(b"/etc/bash.bashrc\0"))
            p1 = bdata.find(t1)
            p2 = bdata.find(t2)
            if p1 != -1 or p2 != -1:
                if p1 != -1:
                    bdata[p1:p1+len(t1)] = r1
                if p2 != -1:
                    bdata[p2:p2+len(t2)] = r2
                with open(bash_bin, "wb") as f:
                    f.write(bdata)
                os.chmod(bash_bin, 0o755)
                print(f"[pack_bootstrap] Patched hardcoded profile paths in {bash_bin}")

        # Write clean SYMLINKS.txt
        sl_out_path = os.path.join(dest, "SYMLINKS.txt")
        with open(sl_out_path, "w", encoding="utf-8") as f:
            f.write("\n".join(new_sl_lines) + "\n")

        if prepatch_pkg:
            prepatch_tree_for_package(dest, prepatch_pkg)

        verify_bootstrap_elf_deps(dest)

        print(f"[pack_bootstrap] Extracted: {total_files - pruned_files} base files "
              f"(pruned {pruned_files} doc/man files, ~{pruned_bytes / (1024 * 1024):.2f} MB)")
        print(f"[pack_bootstrap] Symlinks: {len(new_sl_lines)} total preserved")

        # Create tar.zst or tar.gz archive
        os.makedirs(os.path.dirname(os.path.abspath(out_tar_gz)), exist_ok=True)
        tmp_tar = out_tar_gz + ".tmp"
        if os.path.exists(tmp_tar):
            os.unlink(tmp_tar)

        if out_tar_gz.endswith((".tar.zst", ".tzst")):
            zstd_bin = shutil.which("zstd")
            if not zstd_bin:
                raise RuntimeError("zstd binary required to write .tar.zst archive")
            proc = subprocess.Popen(
                [zstd_bin, "-19", "-T0", "-q", "-f", "-o", tmp_tar],
                stdin=subprocess.PIPE,
            )
            try:
                with tarfile.open(fileobj=proc.stdin, mode="w|") as tar:
                    tar.add(dest, arcname=".")
            finally:
                if proc.stdin:
                    proc.stdin.close()
                rc = proc.wait()
                if rc != 0:
                    raise RuntimeError(f"zstd compression failed with exit code {rc}")
        else:
            with tarfile.open(tmp_tar, "w:gz", compresslevel=9) as tar:
                tar.add(dest, arcname=".")

        os.replace(tmp_tar, out_tar_gz)
        out_size_mb = os.path.getsize(out_tar_gz) / (1024 * 1024)
        print(f"[pack_bootstrap] Successfully wrote: {out_tar_gz} ({out_size_mb:.2f} MB)")

    finally:
        shutil.rmtree(tmp, ignore_errors=True)


def main():
    parser = argparse.ArgumentParser(description="Pack & trim bootstrap archive")
    parser.add_argument("--zip", required=True, help="Path to bootstrap-aarch64.zip")
    parser.add_argument("--out", required=True, help="Path to output bootstrap.tar.gz")
    parser.add_argument("--no-trim", action="store_true", help="Do not prune doc/man files")
    parser.add_argument("--extra-deb", action="append", default=[], help="Extra deb packages to bundle into bootstrap")
    parser.add_argument("--pnpm-tgz", default=None, help="Path to pure-JS pnpm npm tarball to install into lib/node_modules/pnpm")
    parser.add_argument("--prepatch-pkg", default=None, help="Pre-patch ELF/scripts for fixed package ID (e.g. com.dsh)")
    args = parser.parse_args()

    pack_bootstrap(args.zip, args.out, trim=not args.no_trim, extra_debs=args.extra_deb, prepatch_pkg=args.prepatch_pkg, pnpm_tgz=args.pnpm_tgz)


if __name__ == "__main__":
    main()
