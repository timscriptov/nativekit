#!/usr/bin/env python3
"""Read-only source/archive audit. --refresh-upstream fetches exact pinned GitHub objects.
Writes only closure-audit.json and the harfrust upstream-audit.json next to this script.
No Cargo, compiler, archive extraction, or build command is invoked.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import tarfile
import tomllib
import urllib.request

HERE = Path(__file__).resolve().parent
NATIVE = HERE.parents[1]
COMMIT = "efdae3142ab76a2f1524d72cff9e3dfdc5afd7ca"
RAW = "https://raw.githubusercontent.com/harfbuzz/harfrust/" + COMMIT + "/"

def digest(stream):
    value = hashlib.sha256()
    while block := stream.read(65536):
        value.update(block)
    return value.hexdigest()

def file_hash(path):
    with path.open("rb") as stream:
        return digest(stream)

def write_json(path, value):
    path.write_text(json.dumps(value, indent=2, ensure_ascii=False) + "\n")

def fetch(url, maximum=4 * 1024 * 1024):
    request = urllib.request.Request(url, headers={"User-Agent": "NativeKit-source-notice-audit"})
    with urllib.request.urlopen(request, timeout=30) as response:
        data = response.read(maximum + 1)
    assert len(data) <= maximum, "Official response exceeded audit byte budget"
    return data

def upstream_audit(crate, refresh):
    path = HERE / "harfrust-0.5.2/upstream-audit.json"
    if refresh:
        urls = {name: RAW + name for name in ["LICENSE", "Cargo.toml", "harfrust/Cargo.toml", "README.md"]}
        payloads = {name: fetch(url, 1024 * 1024) for name, url in urls.items()}
        commit_url = "https://api.github.com/repos/harfbuzz/harfrust/git/commits/" + COMMIT
        commit_bytes = fetch(commit_url, 1024 * 1024)
        commit = json.loads(commit_bytes)
        assert commit["sha"] == COMMIT
        tree_sha = commit["tree"]["sha"]
        tree_url = "https://api.github.com/repos/harfbuzz/harfrust/git/trees/" + tree_sha + "?recursive=1"
        tree = json.loads(fetch(tree_url))
        assert tree["sha"] == tree_sha and not tree.get("truncated"), "Incomplete pinned upstream tree"
        blobs = {entry["path"]: entry["sha"] for entry in tree["tree"] if entry["type"] == "blob"}
        workspace = tomllib.loads(payloads["Cargo.toml"].decode())["workspace"]["package"]
        original = tomllib.loads((crate / "Cargo.toml.orig").read_text())["package"]
        normalized = tomllib.loads((crate / "Cargo.toml").read_text())["package"]
        for name, value in original.items():
            if isinstance(value, dict) and value.get("workspace") is True:
                assert normalized[name] == workspace[name], "Inherited package manifest mismatch: " + name
        assert workspace["version"] == "0.5.2" and workspace["license"] == "MIT"
        assert payloads["harfrust/Cargo.toml"] == (crate / "Cargo.toml.orig").read_bytes()
        assert payloads["README.md"] == (crate / "README.md").read_bytes()
        assert payloads["LICENSE"] == (HERE / "harfrust-0.5.2/LICENSE").read_bytes()
        generated = {"Cargo.toml", "Cargo.lock", ".cargo_vcs_info.json", ".cargo-ok", ".cargo-checksum.json"}
        records = []
        for file in sorted(crate.rglob("*")):
            if not file.is_file():
                continue
            name = file.relative_to(crate).as_posix()
            if name in generated:
                continue
            upstream = {"Cargo.toml.orig": "harfrust/Cargo.toml", "README.md": "README.md"}.get(name, "harfrust/" + name)
            data = file.read_bytes()
            blob = hashlib.sha1(b"blob " + str(len(data)).encode() + b"\0" + data).hexdigest()
            assert blobs.get(upstream) == blob, "Packaged file differs from pinned upstream: " + name
            records.append({"archivePath": name, "upstreamPath": upstream, "gitBlobSha1": blob, "sha256": hashlib.sha256(data).hexdigest()})
        licenses = sorted(name for name in blobs if PurePosixPath(name).name.upper().startswith(("LICENSE", "COPYING", "NOTICE")))
        assert licenses == ["LICENSE"], "Pinned upstream legal inventory changed"
        report = {"repository": "https://github.com/harfbuzz/harfrust", "commit": COMMIT,
            "gitCommitUrl": commit_url, "gitCommitObjectSha256": hashlib.sha256(commit_bytes).hexdigest(),
            "treeSha": tree["sha"], "treeApiUrl": tree_url, "workspacePackage": workspace,
            "officialFiles": {name: {"url": urls[name], "sha256": hashlib.sha256(data).hexdigest()} for name, data in payloads.items()},
            "packagedFiles": records, "cargoGeneratedArchiveFiles": ["Cargo.toml", "Cargo.lock", ".cargo_vcs_info.json"],
            "upstreamLicensePaths": licenses}
        write_json(path, report)
    report = json.loads(path.read_text())
    assert report["commit"] == COMMIT and report["workspacePackage"]["license"] == "MIT"
    for record in report["packagedFiles"]:
        assert file_hash(crate / record["archivePath"]) == record["sha256"]
    return {"commit": COMMIT, "packagedFilesVerified": len(report["packagedFiles"]),
        "reportSha256": file_hash(path), "manifestArchiveByteIdentity": True}

def main():
    if not __debug__:
        raise RuntimeError("Run without Python optimization so proof assertions execute")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cargo-log", type=Path, required=True)
    parser.add_argument("--cargo-home", type=Path, default=Path(os.environ.get("CARGO_HOME", Path.home() / ".cargo")))
    parser.add_argument("--refresh-upstream", action="store_true")
    args = parser.parse_args()
    compiled = sorted({message["package_id"] for line in args.cargo_log.read_text().splitlines()
        if (message := json.loads(line)).get("reason") == "compiler-artifact"})
    locked = tomllib.loads((NATIVE / "Cargo.lock").read_text())["package"]
    registry = args.cargo_home / "registry"
    records, source_roots = [], []
    for package_id in compiled:
        if not package_id.startswith("registry+"):
            source_roots.append(package_id.rsplit("#", 1)[-1])
            continue
        source, identity = package_id.rsplit("#", 1)
        name, version = identity.split("@", 1)
        entry = next(item for item in locked if item["name"] == name and item["version"] == version and item.get("source") == source)
        checksum = entry["checksum"]
        candidates = sorted(registry.glob("cache/*/" + name + "-" + version + ".crate"))
        archive = next((candidate for candidate in candidates if file_hash(candidate) == checksum), None)
        assert archive is not None, "Missing Cargo-locked checksum-matched archive: " + identity
        crate = next((registry / "src").glob("*/" + name + "-" + version))
        manifest = tomllib.loads((crate / "Cargo.toml").read_text())["package"]
        assert manifest["name"] == name and manifest["version"] == version and manifest.get("license")
        archive_files = set()
        with tarfile.open(archive, "r:gz") as tar:
            members = tar.getmembers()
            assert len(members) <= 10000
            for member in members:
                path = PurePosixPath(member.name)
                assert path.parts[0] == name + "-" + version and ".." not in path.parts
                if member.isdir():
                    continue
                assert member.isfile() and member.size <= 64 * 1024 * 1024, "Unsupported archive member"
                relative = PurePosixPath(*path.parts[1:]).as_posix()
                with tar.extractfile(member) as stream:
                    assert digest(stream) == file_hash(crate / relative), "Extracted file differs from locked archive: " + relative
                archive_files.add(relative)
        extras = {file.relative_to(crate).as_posix() for file in crate.rglob("*") if file.is_file()} - archive_files
        assert extras <= {".cargo-ok", ".cargo-checksum.json"}, "Unexpected extracted package content"
        vcs_path = crate / ".cargo_vcs_info.json"
        vcs = json.loads(vcs_path.read_text()) if vcs_path.is_file() else {}
        license_files = sorted(file for file in crate.rglob("*") if file.is_file()
            and len(file.relative_to(crate).parts) <= 3 and file.name.upper().startswith(("LICENSE", "COPYING", "NOTICE")))
        record = {"crate": name, "version": version, "licenseExpression": manifest["license"],
            "registrySource": source, "registryChecksum": checksum, "archiveSha256": file_hash(archive),
            "archiveFilesVerified": len(archive_files), "vcsCommit": vcs.get("git", {}).get("sha1"),
            "pathInVcs": vcs.get("path_in_vcs"), "legalPayloadOrigin": "locked-registry-archive"}
        if license_files:
            record["legalFiles"] = {file.relative_to(crate).as_posix(): {"sha256": file_hash(file), "bytes": file.stat().st_size} for file in license_files}
            assert all(value["bytes"] > 0 for value in record["legalFiles"].values())
            if name == "memchr":
                assert "LICENSE-MIT" in record["legalFiles"]
                record["legalPayloadNote"] = "COPYING names alternatives; LICENSE-MIT supplies the complete MIT alternative. No Unlicense text is synthesized."
            if "AND Unicode-3.0" in manifest["license"]:
                assert "LICENSE-UNICODE" in record["legalFiles"]
        else:
            supplied = HERE / (name + "-" + version)
            proof = json.loads((supplied / "provenance.json").read_text())
            for field, expected in [("crate", name), ("version", version), ("licenseExpression", manifest["license"]),
                    ("registryChecksum", checksum), ("vcsCommit", record["vcsCommit"])]:
                assert proof[field] == expected, "Supplement provenance mismatch: " + field
            assert proof["upstreamUrl"].startswith("https://") and proof["files"]
            record["legalPayloadOrigin"] = "pinned-upstream-supplement"
            record["legalFiles"] = {}
            for name_in_proof, expected in proof["files"].items():
                file = (supplied / name_in_proof).resolve()
                assert file.is_relative_to(supplied.resolve()) and file_hash(file) == expected and file.stat().st_size > 0
                record["legalFiles"][name_in_proof] = {"sha256": expected, "bytes": file.stat().st_size}
            assert name == "harfrust" and version == "0.5.2", "Additional upstream audit required"
            record["upstreamAudit"] = upstream_audit(crate, args.refresh_upstream)
        records.append(record)
    assert source_roots == ["nativekit-text@0.1.0"], "Unexpected local dependency in compiled closure"
    report = {"schema": 1, "cargoLogSha256": file_hash(args.cargo_log), "cargoLockSha256": file_hash(NATIVE / "Cargo.lock"),
        "compiledPackageCount": len(compiled), "localRootPackages": source_roots, "registryPackageCount": len(records),
        "noticeSearchDepth": 3, "unresolvedPackages": [], "packages": records}
    write_json(HERE / "closure-audit.json", report)
    print(json.dumps({"compiled": len(compiled), "registry": len(records), "supplements": [item["crate"] + "-" + item["version"] for item in records if item["legalPayloadOrigin"] != "locked-registry-archive"], "unresolved": []}))

if __name__ == "__main__":
    main()
