#!/usr/bin/env python3
"""Add the Termux OpenSSH client to a prepared Mobile Codex Android runtime."""
from __future__ import annotations

import argparse
import json
from pathlib import Path
import re
import tarfile
import tempfile
import zipfile

import prepare_devtools as devtools


LOCK_PATH = devtools.ROOT / "tools/ssh-client-lock.json"
SSH_CONFIG = "etc/ssh/ssh_config"


def ssh_config(data: bytes) -> bytes:
    # Android reports /data as the passwd home for app UIDs. OpenSSH supports
    # environment expansion for these file options, unlike its implicit defaults.
    return data + b"""
# Mobile Codex app-private SSH state.
Host *
    UserKnownHostsFile ${HOME}/.ssh/known_hosts ${HOME}/.ssh/known_hosts2
    IdentityFile ${HOME}/.ssh/id_rsa
    IdentityFile ${HOME}/.ssh/id_ecdsa
    IdentityFile ${HOME}/.ssh/id_ecdsa_sk
    IdentityFile ${HOME}/.ssh/id_ed25519
    IdentityFile ${HOME}/.ssh/id_ed25519_sk
"""


def read_files(package: dict) -> dict[str, bytes]:
    name, digest, filename = (package[key] for key in ("name", "sha256", "filename"))
    if (not re.fullmatch(r"[a-z0-9-]+", name) or not re.fullmatch(r"[0-9a-f]{64}", digest)
            or not re.fullmatch(r"pool/[a-zA-Z0-9+._:/-]+\.deb", filename) or ".." in filename.split("/")):
        raise devtools.PackagingError("invalid SSH client package lock entry")
    cached = devtools.CACHE_DIR / f"{name}-{digest[:16]}.deb"
    devtools.download(devtools.POOL_URL + filename, cached, digest)
    archive_type, raw = devtools.deb_data_tar(cached)
    selected = {}
    with devtools.open_tar(archive_type, raw) as archive:
        for path in package["files"]:
            if not devtools.SAFE_MEMBER.fullmatch(path) or ".." in path.split("/") or path.startswith("/"):
                raise devtools.PackagingError(f"unsafe SSH file: {path}")
            member = archive.getmember(f"./data/data/com.termux/files/usr/{path}")
            if not member.isfile():
                raise devtools.PackagingError(f"SSH client file is not a regular file: {path}")
            stream = archive.extractfile(member)
            if stream is None:
                raise devtools.PackagingError(f"cannot read SSH client file: {path}")
            selected[path] = stream.read()
    if package.get("sourceNotice"):
        source = package["sources"][0]
        cached_source = devtools.CACHE_DIR / f"{name}-notice-{source['sha256'][:16]}.tar.gz"
        devtools.download(source["url"], cached_source, source["sha256"])
        with tarfile.open(cached_source, "r:gz") as archive:
            notice = archive.getmember(package["sourceNotice"])
            if not notice.isfile():
                raise devtools.PackagingError(f"invalid SSH license notice: {name}")
            stream = archive.extractfile(notice)
            if stream is None:
                raise devtools.PackagingError(f"missing SSH license notice: {name}")
            selected[f"share/doc/{name}/copyright"] = stream.read()
    return selected


def add_client(assets: Path, native: Path) -> None:
    lock = json.loads(LOCK_PATH.read_text(encoding="utf-8"))
    if lock.get("schema") != 1 or lock.get("architecture") != "aarch64":
        raise devtools.PackagingError("unsupported SSH client lock format")
    manifest_path = assets / "manifest.json"
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    payload_path = assets / manifest["payload"]["file"]
    if devtools.sha256_file(payload_path) != manifest["payload"]["sha256"]:
        raise devtools.PackagingError("base runtime payload hash mismatch")
    lock_digest = devtools.sha256_file(LOCK_PATH)
    if manifest.get("sshClientLockSha256") == lock_digest:
        print("OpenSSH client already prepared")
        return
    if "ssh" in manifest["commands"]:
        raise devtools.PackagingError("restore the base runtime before changing versions of the SSH client")
    manifest_links = manifest["links"]
    natives = manifest["nativeFiles"]
    needed_names = {
        Path(path).name: link["native"] for path, link in manifest_links.items()
        if path.startswith("lib/") and "/" not in path.removeprefix("lib/") and "native" in link
    }
    with tempfile.TemporaryDirectory(prefix="mobile-codex-ssh-", dir=assets) as temporary:
        staging = Path(temporary)
        lief = devtools.require_lief()
        with zipfile.ZipFile(payload_path) as archive:
            payload = {path: archive.read(path) for path in archive.namelist()}
        records = []
        for package in lock["packages"]:
            for path, data in read_files(package).items():
                if path in payload or path in manifest_links:
                    raise devtools.PackagingError(f"SSH would overwrite a base runtime file: {path}")
                info = devtools.elf_info(data)
                if info is None:
                    payload[path] = ssh_config(data) if path == SSH_CONFIG else data
                    continue
                kind = devtools.elf_kind(path, info)
                name = devtools.stable_native_name(path, data, kind)
                if name in natives or (staging / name).exists() or (staging / (name + ".original")).exists():
                    raise devtools.PackagingError(f"SSH native filename collision: {name}")
                original = staging / (name + ".original")
                patched, patches = devtools.patch_shell(data)
                original.write_bytes(patched)
                binary = lief.parse(str(original))
                if binary is None or not isinstance(binary, lief.ELF.Binary):
                    raise devtools.PackagingError(f"unreadable SSH binary: {path}")
                if kind == "dependency":
                    alias = devtools.lief_soname(binary, lief) or Path(path).name
                    if alias in needed_names:
                        raise devtools.PackagingError(f"duplicate SSH library name: {alias}")
                    needed_names[alias] = name
                records.append((package["name"], path, name, kind, patches))

        available = {record[2] for record in records} | set(natives) | set(manifest["appOwnedNative"]) | devtools.SYSTEM_NEEDED
        for package, path, name, kind, patches in records:
            source, output = staging / (name + ".original"), staging / name
            soname, needed = devtools.rewrite_elf(source, output, needed_names, name)
            missing = set(needed) - available
            if missing:
                raise devtools.PackagingError(f"{path} is missing Android runtime libraries: {sorted(missing)}")
            native_record = {"sha256": devtools.sha256_file(output), "kind": kind, "source": path,
                "package": package, "soname": soname, "needed": needed, "shellPathPatches": patches}
            natives[name] = native_record
            manifest_links[path] = {"native": name}
            manifest["requiredNative"].append(name)
            references = devtools.termux_prefix_reference_count(output.read_bytes())
            if references:
                manifest["termuxPrefixReferences"].append({
                    "native": name, "source": path, "count": references,
                    "pathAdapter": "libmc_exec.so", "requiredEnvironment": [],
                })

        for command in ("ssh", "ssh-keygen"):
            manifest["commands"][command] = manifest_links[f"bin/{command}"]
        manifest["versions"]["ssh"] = next(p["version"] for p in lock["packages"] if p["name"] == "openssh")
        manifest["packages"].extend(lock["packages"])
        manifest["sshClientLockSha256"] = lock_digest
        manifest["links"] = dict(sorted(manifest_links.items()))
        new_payload = staging / payload_path.name
        devtools.make_zip(payload, new_payload)
        devtools.validate_payload_archive(new_payload)
        manifest["payload"].update(sha256=devtools.sha256_file(new_payload), size=new_payload.stat().st_size)
        new_manifest = staging / manifest_path.name
        new_manifest.write_text(json.dumps(manifest, indent=2, sort_keys=True) + "\n", encoding="utf-8")
        for _, _, name, _, _ in records:
            (staging / name).replace(native / name)
        new_payload.replace(payload_path)
        new_manifest.replace(manifest_path)
    print(f"Prepared OpenSSH {manifest['versions']['ssh']} client with {len(records)} Android binaries")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--assets", type=Path, default=devtools.OUTPUT_DIR)
    parser.add_argument("--native", type=Path, default=devtools.NATIVE_DIR)
    args = parser.parse_args()
    add_client(args.assets, args.native)
