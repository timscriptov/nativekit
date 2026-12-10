#!/usr/bin/env python3
"""Collect exact locked registry copyright notices without invoking a compiler.
Run through the session's managed nativekit-task wrapper. No target code is built or executed.
"""
import argparse
import hashlib
import io
import json
import os
import pathlib
import tarfile
import tomllib
import urllib.error
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parent
PREFIXES = ("LICENSE", "LICENCE", "COPYING", "NOTICE", "PATENTS")


def digest(data):
    return hashlib.sha256(data).hexdigest()


def fetch(url, limit=64 * 1024 * 1024):
    with urllib.request.urlopen(url, timeout=45) as response:
        data = response.read(limit + 1)
    if len(data) > limit:
        raise RuntimeError("Oversize notice source: " + url)
    return data


def safe_parts(path):
    parts = pathlib.PurePosixPath(path).parts
    if not parts or path.startswith("/") or ".." in parts or "\\" in path:
        raise RuntimeError("Unsafe notice path: " + path)
    return parts


def complete(entry, package, destination):
    if entry.get("checksum") != package["checksum"] or entry.get("noticeStatus", "collected") != "collected" or not entry.get("notices"):
        return False
    for name in entry["notices"]:
        path = destination.joinpath(*safe_parts(name))
        if not path.is_file():
            return False
        expected = entry.get("noticeSha256", {}).get(name)
        if expected is not None and digest(path.read_bytes()) != expected:
            return False
    return True


def archive_bytes(package, caches):
    filename = package["name"] + "-" + package["version"] + ".crate"
    cargo = pathlib.Path(os.environ.get("CARGO_HOME", pathlib.Path.home() / ".cargo"))
    candidates = [pathlib.Path(cache) / filename for cache in caches]
    candidates += sorted((cargo / "registry/cache").glob("*/" + filename))
    for path in candidates:
        if path.is_file():
            data = path.read_bytes()
            if digest(data) != package["checksum"]:
                raise RuntimeError("Local crate checksum mismatch: " + str(path))
            return data
    url = f'https://crates.io/api/v1/crates/{package["name"]}/{package["version"]}/download'
    data = fetch(url)
    if digest(data) != package["checksum"]:
        raise RuntimeError("Registry crate checksum mismatch: " + filename)
    return data


def notice_name(name, data):
    leaf = pathlib.PurePosixPath(name).name.upper()
    return leaf.startswith(PREFIXES) or (leaf == "AUTHORS" and b"Permission is hereby granted" in data and b"COPYRIGHT" in data.upper())


def collect(package, destination, caches, overrides, trees):
    data = archive_bytes(package, caches)
    contents = {}
    with tarfile.open(fileobj=io.BytesIO(data)) as archive:
        for member in archive.getmembers():
            parts = safe_parts(member.name)[1:]
            if member.isfile() and parts:
                name = "/".join(parts)
                # Non-notice binary import libraries are used only for pinned source-equivalence proof.
                contents[name] = archive.extractfile(member).read()
    if "Cargo.toml" not in contents:
        raise RuntimeError("Missing source manifest: " + package["name"])
    manifest = tomllib.loads(contents["Cargo.toml"].decode())["package"]
    vcs = json.loads(contents[".cargo_vcs_info.json"]) if ".cargo_vcs_info.json" in contents else None
    notices = {}
    origins = {}
    for name, body in contents.items():
        if notice_name(name, body):
            notices[name] = body
            origins[name] = {"kind": "locked-registry-archive", "path": name}
    repository = manifest.get("repository", "").removesuffix(".git")
    revision = (vcs or {}).get("git", {}).get("sha1")
    proof = None
    override = overrides.get(package["name"] + "@" + package["version"])
    if not notices and override:
        if override["checksum"] != package["checksum"] or override["repository"] != repository:
            raise RuntimeError("Upstream notice override no longer matches the lock/manifest")
        revision = override["revision"]
        repo = repository.removeprefix("https://github.com/")
        key = repo + "/" + revision
        if key not in trees:
            trees[key] = json.loads(fetch(f'https://api.github.com/repos/{repo}/git/trees/{revision}?recursive=1', 4 * 1024 * 1024))
        tree = trees[key]
        if tree.get("truncated"):
            raise RuntimeError("Cannot verify a truncated upstream tree")
        blobs = {item["path"]: item["sha"] for item in tree.get("tree", []) if item["type"] == "blob"}
        matched = 0
        for name, body in contents.items():
            if name in ("Cargo.toml", ".cargo_vcs_info.json"):
                continue  # Cargo-generated registry metadata is bound by the .crate SHA-256 instead.
            upstream = override["path_in_vcs"] + "/" + ("Cargo.toml" if name == "Cargo.toml.orig" else name)
            git_sha = hashlib.sha1(b"blob " + str(len(body)).encode() + b"\0" + body).hexdigest()
            if blobs.get(upstream) != git_sha:
                raise RuntimeError("Pinned upstream crate payload mismatch: " + upstream)
            matched += 1
        if not matched:
            raise RuntimeError("Pinned notice override has no verified source payload")
        proof = {"method": "Every non-generated archive file, including import libraries, matched the exact upstream Git blob SHA-1",
                 "matchedFiles": matched, "pathInVcs": override["path_in_vcs"], "tree": tree["sha"]}
    if not notices and repository.startswith("https://github.com/") and revision:
        repo = repository.removeprefix("https://github.com/").split("/")[:2]
        for filename in ("LICENSE", "LICENSE-MIT", "LICENSE-APACHE", "LICENSE.md", "LICENSE.txt", "LICENCE", "COPYING", "AUTHORS"):
            origin = "https://raw.githubusercontent.com/" + "/".join(repo) + "/" + revision + "/" + filename
            try:
                body = fetch(origin, 1024 * 1024)
            except urllib.error.HTTPError as error:
                if error.code == 404:
                    continue
                raise
            if notice_name(filename, body):
                notices[filename] = body
                origins[filename] = {"kind": "exact-upstream-revision", "url": origin}
        if not notices:
            key = "/".join(repo) + "/" + revision
            if key not in trees:
                try:
                    trees[key] = json.loads(fetch("https://api.github.com/repos/" + "/".join(repo) + "/git/trees/" + revision + "?recursive=1", 4 * 1024 * 1024))
                except urllib.error.HTTPError as error:
                    if error.code not in (404, 422):
                        raise
                    trees[key] = {}
            paths = [item["path"] for item in trees[key].get("tree", []) if item.get("type") == "blob"
                     and any(part.upper().startswith(PREFIXES) for part in safe_parts(item["path"]))]
            for filename in paths[:32]:
                origin = "https://raw.githubusercontent.com/" + "/".join(repo) + "/" + revision + "/" + filename
                notices[filename] = fetch(origin, 1024 * 1024)
                origins[filename] = {"kind": "exact-upstream-revision", "url": origin}
    destination.mkdir(parents=True, exist_ok=True)
    for name, body in notices.items():
        target = destination.joinpath(*safe_parts(name))
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(body)
    url = f'https://crates.io/api/v1/crates/{package["name"]}/{package["version"]}/download'
    source = {"repository": repository, "revision": revision, "recordedVcs": vcs, "archive": url, "checksum": package["checksum"],
              "reason": "Exact locked archive and recorded upstream revision" if not proof else "Archive omitted VCS metadata; pinned upstream revision verified against its entire non-generated payload",
              "notices": {name: dict(origin, sha256=digest(notices[name])) for name, origin in origins.items()}}
    if proof:
        source["sourceEquivalence"] = proof
    if notices:
        (destination / "SOURCE.json").write_text(json.dumps(source, indent=2) + "\n")
        (destination / "UNRESOLVED.json").unlink(missing_ok=True)
    else:
        evidence = {"reason": "Registry archive omitted full license/notice files; recorded upstream revision did not expose corresponding files. No current-branch license or invented attribution substituted.",
                    "licenseDeclaration": manifest.get("license"), "authors": manifest.get("authors"), "repository": repository,
                    "vcs": vcs, "source": url, "checksum": package["checksum"]}
        if "README.md" in contents:
            evidence["readmeEvidence"] = {"archivePath": "README.md", "sha256": digest(contents["README.md"])}
        (destination / "UNRESOLVED.json").write_text(json.dumps(evidence, indent=2) + "\n")
    return {"name": package["name"], "version": package["version"], "checksum": package["checksum"], "license": manifest.get("license"),
            "source": url, "notices": sorted(notices), "noticeStatus": "collected" if notices else "unresolved",
            "noticeSha256": {name: digest(body) for name, body in sorted(notices.items())}}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", required=True)
    parser.add_argument("--archive-cache", action="append", default=[], help="Additional local directory of exact checksum-verified .crate archives")
    args = parser.parse_args()
    out = pathlib.Path(args.output)
    out.mkdir(parents=True, exist_ok=True)
    overrides_path = ROOT / "notices/upstream-revisions.json"
    overrides = json.loads(overrides_path.read_text()) if overrides_path.is_file() else {}
    inventory = []
    trees = {}
    for package in tomllib.loads((ROOT / "Cargo.lock").read_text())["package"]:
        if not package.get("source", "").startswith("registry+"):
            continue
        destination = out / (package["name"] + "-" + package["version"])
        cached = destination / "package.json"
        if cached.is_file():
            entry = json.loads(cached.read_text())
            if complete(entry, package, destination):
                inventory.append(entry)
                continue
        entry = collect(package, destination, args.archive_cache, overrides, trees)
        inventory.append(entry)
        cached.write_text(json.dumps(entry, indent=2) + "\n")
    (out / "dependencies.json").write_text(json.dumps(inventory, indent=2) + "\n")
    unresolved = [entry for entry in inventory if not entry["notices"]]
    (out / "unresolved-notices.json").write_text(json.dumps(unresolved, indent=2) + "\n")
    print(f"Inventoried {len(inventory)} exact locked dependencies; {len(unresolved)} unresolved upstream notice sets")
    return 1 if unresolved else 0


if __name__ == "__main__":
    raise SystemExit(main())
