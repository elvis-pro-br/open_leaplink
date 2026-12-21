#!/usr/bin/env python3
"""Reconstruct verified LeapOS installation files from leaplog ZIPs (stdlib only)."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import tempfile
import zipfile

PART_BYTES = 4 * 1024 * 1024
HASH = re.compile(r"[0-9a-f]{64}\Z")
PACKAGE = re.compile(r"[A-Za-z0-9_.]+\Z")
CHUNK_FIELDS = ("artifactId", "packageName", "versionCode", "kind", "name", "source",
                "size", "modified", "sha256", "part", "parts", "offset", "bytes", "partSha256")


def digest(data):
    return hashlib.sha256(data).hexdigest()


def safe_target(root, *parts):
    target = root.joinpath(*parts)
    if not target.resolve().is_relative_to(root.resolve()):
        raise ValueError("output path escapes destination")
    target.parent.mkdir(parents=True, exist_ok=True)
    return target


def read_json(archive, name, limit):
    member = archive.getinfo(name)
    if member.file_size > limit:
        raise ValueError(f"oversized {name}")
    return json.loads(archive.read(name))


def reconstruct(inputs, destination):
    root = Path(destination).resolve()
    root.mkdir(parents=True, exist_ok=True)
    paths = set()
    for supplied in inputs:
        path = Path(supplied)
        paths.update(path.rglob("*.zip") if path.is_dir() else [path])
    groups = {}
    inventories = set()
    for path in sorted(paths):
        with zipfile.ZipFile(path) as archive:
            members = archive.namelist()
            if "inventory.json" in members:
                metadata = read_json(archive, "inventory.json", 64 * 1024 * 1024)
                if metadata.get("type") == "leapos_app_inventory":
                    raw = archive.read("inventory.json")
                    inventory_id = digest(raw)
                    safe_target(root, "inventories", f"{inventory_id}.json").write_bytes(raw)
                    inventories.add(inventory_id)
            if "collection_status.json" in members:
                metadata = read_json(archive, "collection_status.json", 16 * 1024 * 1024)
                if metadata.get("type") == "leapos_app_collection_status":
                    raw = archive.read("collection_status.json")
                    safe_target(root, "statuses", f"{digest(raw)}.json").write_bytes(raw)
            if "manifest.json" not in members:
                continue  # ordinary diagnostic ZIPs remain unchanged
            manifest = read_json(archive, "manifest.json", 16 * 1024)
            if not isinstance(manifest, dict):
                raise ValueError("chunk manifest must be an object")
            if not all(field in manifest for field in CHUNK_FIELDS):
                raise ValueError("incomplete chunk manifest")
            # Builds before this fix omitted default-valued Kotlin fields. Infer only those
            # two fields, and subject legacy ZIPs to exactly the same checks as new ZIPs.
            manifest.setdefault("type", "leapos_app_part")
            manifest.setdefault("schema", 1)
            if manifest["type"] != "leapos_app_part":
                raise ValueError("unsupported chunk type")
            if type(manifest["schema"]) is not int or manifest["schema"] != 1:
                raise ValueError("unsupported chunk schema")
            if any(members.count(name) != 1 for name in ("manifest.json", "payload.bin")):
                raise ValueError("missing or duplicate chunk member")
            for field in ("artifactId", "sha256", "partSha256"):
                if not isinstance(manifest.get(field), str) or not HASH.fullmatch(manifest[field]):
                    raise ValueError(f"invalid {field}")
            if not isinstance(manifest["packageName"], str) or not PACKAGE.fullmatch(manifest["packageName"]):
                raise ValueError("invalid package name")
            if any(not isinstance(manifest[key], str) or not manifest[key] for key in ("name", "kind", "source")):
                raise ValueError("invalid chunk file metadata")
            name = manifest["name"]
            if not name or name in (".", "..") or "/" in name or "\\" in name or ":" in name:
                raise ValueError("invalid file name")
            for field in ("part", "parts", "offset", "bytes", "size", "modified", "versionCode"):
                if type(manifest.get(field)) is not int or manifest[field] < 0:
                    raise ValueError(f"invalid {field}")
            expected_parts = max(1, (manifest["size"] + PART_BYTES - 1) // PART_BYTES)
            part = manifest["part"]
            offset = part * PART_BYTES
            if (manifest["parts"] != expected_parts or part >= expected_parts or
                    manifest["offset"] != offset or
                    manifest["bytes"] != min(PART_BYTES, manifest["size"] - offset)):
                raise ValueError("inconsistent chunk boundaries")
            identity = "\n".join(str(manifest[key]) for key in
                ("packageName", "versionCode", "kind", "source", "size", "modified"))
            if digest(identity.encode()) != manifest["artifactId"]:
                raise ValueError("artifact identity mismatch")
            member = archive.getinfo("payload.bin")
            if member.file_size != manifest["bytes"] or member.file_size > PART_BYTES:
                raise ValueError("payload size mismatch")
            if digest(archive.read(member)) != manifest["partSha256"]:
                raise ValueError("chunk checksum mismatch")
            group = groups.setdefault(manifest["artifactId"], {"manifest": manifest, "parts": {}})
            stable = ("packageName", "versionCode", "kind", "name", "source", "size", "modified", "sha256", "parts")
            if any(group["manifest"][field] != manifest[field] for field in stable):
                raise ValueError("conflicting chunks for the same artifact")
            previous = group["parts"].get(part)
            if previous and previous[1] != manifest["partSha256"]:
                raise ValueError("conflicting duplicate part")
            group["parts"][part] = (path, manifest["partSha256"])

    results = []
    for artifact_id, group in sorted(groups.items()):
        manifest = group["manifest"]
        result = {key: manifest[key] for key in ("packageName", "versionCode", "kind", "name", "source", "sha256", "size")}
        result["artifactId"] = artifact_id
        missing = [part for part in range(manifest["parts"]) if part not in group["parts"]]
        if missing:
            result.update(status="incomplete", missingParts=missing)
        else:
            target = safe_target(root, manifest["packageName"], str(manifest["versionCode"]), artifact_id, manifest["name"])
            handle, temporary = tempfile.mkstemp(prefix=".reassemble-", dir=target.parent)
            try:
                full_hash = hashlib.sha256()
                written = 0
                with os.fdopen(handle, "wb") as output:
                    for part in range(manifest["parts"]):
                        chunk_path, part_hash = group["parts"][part]
                        with zipfile.ZipFile(chunk_path) as archive:
                            data = archive.read("payload.bin")
                        if digest(data) != part_hash:
                            raise ValueError("chunk changed during reconstruction")
                        output.write(data)
                        full_hash.update(data)
                        written += len(data)
                if written != manifest["size"] or full_hash.hexdigest() != manifest["sha256"]:
                    raise ValueError("reassembled file checksum mismatch")
                os.replace(temporary, target)
                result.update(status="complete", output=str(target.relative_to(root)))
            finally:
                if os.path.exists(temporary):
                    os.unlink(temporary)
        results.append(result)
    catalog = {"schema": 1, "inventories": sorted(inventories), "artifacts": results}
    safe_target(root, "catalog.json").write_text(json.dumps(catalog, ensure_ascii=False, indent=2), encoding="utf-8")
    return catalog


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("inputs", nargs="+", help="ZIP files or directories downloaded from leaplog")
    parser.add_argument("--output", required=True, help="directory for verified files and metadata")
    args = parser.parse_args()
    try:
        catalog = reconstruct(args.inputs, args.output)
    except (ValueError, KeyError, OSError, zipfile.BadZipFile) as error:
        parser.exit(1, f"Reconstruction failed: {error}\n")
    completed = sum(item["status"] == "complete" for item in catalog["artifacts"])
    pending = len(catalog["artifacts"]) - completed
    print(f"Verified files: {completed}; incomplete: {pending}; inventories: {len(catalog['inventories'])}")
    return 2 if pending else 0


if __name__ == "__main__":
    raise SystemExit(main())
