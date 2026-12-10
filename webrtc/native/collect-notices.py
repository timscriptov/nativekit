#!/usr/bin/env python3
"""Collect exact locked registry copyright notices without invoking a compiler.
Run through the session's managed nativekit-task wrapper. No target code is built or executed.
"""
import argparse
import copy
import difflib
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
NETWORK_ALLOWED = True


def digest(data):
    return hashlib.sha256(data).hexdigest()


def fetch(url, limit=64 * 1024 * 1024):
    if not NETWORK_ALLOWED:
        raise RuntimeError("Network disabled; exact cached evidence required: " + url)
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


def git_blob(data):
    return hashlib.sha1(b"blob " + str(len(data)).encode() + b"\0" + data).hexdigest()


def evidence_bytes(override, name, blobs=None, upstream=None):
    record = override["evidence"][name]
    path = (ROOT / "notices").joinpath(*safe_parts(record["file"]))
    body = path.read_bytes()
    if digest(body) != record["sha256"]:
        raise RuntimeError("Corrupt pinned upstream evidence: " + name)
    if upstream is not None:
        expected_url = override["repository"].replace("https://github.com/", "https://raw.githubusercontent.com/") + "/" + override["revision"] + "/" + upstream
        if record["url"] != expected_url or blobs.get(upstream) != git_blob(body):
            raise RuntimeError("Pinned upstream evidence is not the expected Git blob: " + upstream)
    return body


def replace_manifest_line(text, section, before, after):
    current = None
    changed = 0
    lines = []
    for line in text.splitlines(keepends=True):
        value = line.removesuffix("\n")
        if value.startswith("[") and value.endswith("]"):
            current = value[1:-1]
        if current == section and value == before:
            line = after + ("\n" if line.endswith("\n") else "")
            changed += 1
        lines.append(line)
    if changed != 1:
        raise RuntimeError("Publication rule does not identify exactly one original manifest line")
    return "".join(lines)


def publication_metadata(package, contents, override, blobs):
    # Cargo.toml.orig is authored payload, never excluded or called Cargo-generated.
    raw = evidence_bytes(override, "manifest", blobs, override["path_in_vcs"] + "/Cargo.toml")
    if evidence_bytes(override, "archiveOriginal") != contents["Cargo.toml.orig"] or evidence_bytes(override, "archiveNormalized") != contents["Cargo.toml"]:
        raise RuntimeError("Retained archive manifest bytes do not match the checksum-verified crate")
    expected_diff = "".join(difflib.unified_diff(raw.decode().splitlines(True), contents["Cargo.toml.orig"].decode().splitlines(True),
        fromfile="official/" + override["revision"] + "/" + override["path_in_vcs"] + "/Cargo.toml",
        tofile="locked/" + package["name"] + "-" + package["version"] + "/Cargo.toml.orig"))
    if evidence_bytes(override, "manifestDiff") != expected_diff.encode():
        raise RuntimeError("Retained manifest diff does not describe the exact byte streams")
    workspace_raw = evidence_bytes(override, "workspace", blobs, "Cargo.toml")
    upstream = tomllib.loads(raw.decode())
    published = tomllib.loads(contents["Cargo.toml.orig"].decode())
    normalized = tomllib.loads(contents["Cargo.toml"].decode())
    workspace = tomllib.loads(workspace_raw.decode())["workspace"]
    expected = copy.deepcopy(upstream)
    expected_text = raw.decode()
    changes = []
    rules = override["publicationMetadata"]
    if set(rules) - {"packageVersion", "dependencies"}:
        raise RuntimeError("Unknown publication-metadata rule")
    audit = json.loads(evidence_bytes(override, "inventory"))
    rows = {row["archivePath"]: row for row in audit["files"]}
    if len(rows) != len(audit["files"]) or set(rows) != set(contents) or audit["checksum"] != package["checksum"] or audit["candidateRevision"] != override["revision"] or audit["repository"] != override["repository"]:
        raise RuntimeError("Retained source-file inventory no longer covers the exact crate/candidate")
    for name, body in contents.items():
        if rows[name]["size"] != len(body) or rows[name]["sha256"] != digest(body) or rows[name]["gitBlobSha1"] != git_blob(body):
            raise RuntimeError("Retained source-file inventory hash mismatch: " + name)
    version = rules.get("packageVersion")
    if version:
        if set(version) != {"from", "to"}:
            raise RuntimeError("Unknown publication package-version rule")
        if upstream["package"]["version"] != version["from"] or published["package"]["version"] != version["to"] or version["to"] != package["version"]:
            raise RuntimeError("Unapproved publication package-version change")
        expected["package"]["version"] = version["to"]
        expected_text = replace_manifest_line(expected_text, "package", 'version = "' + version["from"] + '"', 'version = "' + version["to"] + '"')
        changes.append({"field": "package.version", "upstream": version["from"], "published": version["to"]})
    if published["package"]["name"] != package["name"] or published["package"]["version"] != package["version"]:
        raise RuntimeError("Published manifest differs from locked package identity")
    for rule in rules["dependencies"]:
        if set(rule) != {"section", "name", "version"}:
            raise RuntimeError("Unknown publication dependency rule")
        section, name, version = rule["section"], rule["name"], rule["version"]
        if section not in ("dependencies", "build-dependencies", "dev-dependencies") or name not in ("precis-core", "precis-tools"):
            raise RuntimeError("Dependency is outside the publication-metadata allowlist")
        if expected[section][name] != {"workspace": True} or published[section][name] != version:
            raise RuntimeError("Publication dependency changes more than workspace-to-version spelling")
        # Only a plain local workspace sibling is permitted: no discarded features,
        # aliases, default-features, optionality, alternate registry/git or path changes.
        if workspace["dependencies"][name] != {"path": name} or name not in workspace["members"]:
            raise RuntimeError("Workspace dependency has unsupported path/options")
        sibling = tomllib.loads(evidence_bytes(override, name, blobs, name + "/Cargo.toml").decode())["package"]
        if sibling["name"] != name or sibling["version"] != version:
            raise RuntimeError("Published dependency version does not match the official workspace sibling")
        if normalized.get(section, {}).get(name) != {"version": version}:
            raise RuntimeError("Normalized registry dependency changes publication semantics")
        expected[section][name] = version
        expected_text = replace_manifest_line(expected_text, section, name + ".workspace = true", name + ' = "' + version + '"')
        changes.append({"field": section + "." + name, "upstream": {"workspace": True}, "workspace": {"path": name},
                        "workspacePackage": {"name": sibling["name"], "version": sibling["version"]}, "published": version,
                        "normalizedRegistry": normalized[section][name]})
    if expected != published or expected_text.encode() != contents["Cargo.toml.orig"]:
        # Includes whitespace/comments/copyright headers, not only parsed TOML values.
        raise RuntimeError("Authored manifest bytes differ outside explicitly permitted publication metadata")
    # Check all dependencies, including unchanged inherited external requirements, against
    # the exact packaged normalized manifest rather than assuming Cargo preserved them.
    for section in ("dependencies", "build-dependencies", "dev-dependencies"):
        resolved = {}
        for name, value in published.get(section, {}).items():
            if value == {"workspace": True}:
                value = workspace["dependencies"][name]
            if isinstance(value, str):
                value = {"version": value}
            if not isinstance(value, dict) or "path" in value or "workspace" in value:
                raise RuntimeError("Unresolved/unsupported published dependency semantics")
            resolved[name] = value
        if resolved != normalized.get(section, {}):
            raise RuntimeError("Packaged dependencies differ from resolved authored manifest")
    for key in ("license", "license-file", "authors", "repository", "homepage", "edition", "rust-version", "name", "version"):
        if published["package"].get(key) != normalized["package"].get(key):
            raise RuntimeError("Packaged license/identity metadata changed: " + key)
    if published.get("features", {}) != normalized.get("features", {}) or published.get("target", {}) != normalized.get("target", {}):
        raise RuntimeError("Packaged feature/target dependency semantics changed")
    return {"method": "Identical authored code plus explicitly validated publication metadata; not an exact whole-payload match",
            "upstreamManifestSha256": digest(raw), "archiveOriginalManifestSha256": digest(contents["Cargo.toml.orig"]),
            "archiveNormalizedManifestSha256": digest(contents["Cargo.toml"]), "workspaceManifestSha256": digest(workspace_raw),
            "allowedDifferences": changes, "unchangedMetadata": {key: published["package"].get(key) for key in ("license", "authors", "repository")},
            "unchangedFeatures": published.get("features", {}), "evidence": override["evidence"]}


def collect(package, destination, caches, overrides, trees):
    data = archive_bytes(package, caches)
    override = overrides.get(package["name"] + "@" + package["version"])
    contents = {}
    with tarfile.open(fileobj=io.BytesIO(data)) as archive:
        for member in archive.getmembers():
            parts = safe_parts(member.name)[1:]
            if member.isfile() and parts:
                name = "/".join(parts)
                # Only overrides need the full authored payload; ordinary notice inventory
                # need not retain large vendored crypto sources/binaries in memory.
                leaf = pathlib.PurePosixPath(name).name.upper()
                if override or name in ("Cargo.toml", ".cargo_vcs_info.json", "README.md") or leaf.startswith(PREFIXES) or leaf == "AUTHORS":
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
    if not notices and override:
        if override["checksum"] != package["checksum"] or override["repository"] != repository:
            raise RuntimeError("Upstream notice override no longer matches the lock/manifest")
        revision = override["revision"]
        repo = repository.removeprefix("https://github.com/")
        key = repo + "/" + revision
        if key not in trees:
            tree_url = f'https://api.github.com/repos/{repo}/git/trees/{revision}?recursive=1'
            if override.get("publicationMetadata"):
                if override["evidence"]["tree"]["url"] != tree_url:
                    raise RuntimeError("Pinned tree evidence URL changed")
                trees[key] = json.loads(evidence_bytes(override, "tree"))
            else:
                trees[key] = json.loads(fetch(tree_url, 4 * 1024 * 1024))
        tree = trees[key]
        if tree.get("truncated"):
            raise RuntimeError("Cannot verify a truncated upstream tree")
        blobs = {item["path"]: item["sha"] for item in tree.get("tree", []) if item["type"] == "blob"}
        metadata = publication_metadata(package, contents, override, blobs) if override.get("publicationMetadata") else None
        matched = 0
        inventory = []
        for name, body in sorted(contents.items()):
            row = {"archivePath": name, "size": len(body), "sha256": digest(body), "gitBlobSha1": git_blob(body)}
            if name in ("Cargo.toml", ".cargo_vcs_info.json"):
                row["comparison"] = "excluded-generated-packaging-file"
            elif name == "Cargo.lock" and metadata:
                if not body.startswith(b"# This file is automatically @generated by Cargo.") or any(path.endswith("Cargo.lock") for path in blobs):
                    raise RuntimeError("Cargo.lock cannot be classified as generated package metadata")
                row["comparison"] = "excluded-generated-package-lock"
            else:
                upstream = override["path_in_vcs"] + "/" + ("Cargo.toml" if name == "Cargo.toml.orig" else name)
                row.update({"upstreamPath": upstream, "upstreamGitBlobSha1": blobs.get(upstream)})
                if name == "Cargo.toml.orig" and metadata:
                    row["comparison"] = "validated-disclosed-publication-metadata-differences"
                else:
                    if blobs.get(upstream) != row["gitBlobSha1"]:
                        raise RuntimeError("Pinned upstream crate payload mismatch: " + upstream)
                    row["comparison"] = "exact"
                    matched += 1
            inventory.append(row)
        if not matched:
            raise RuntimeError("Pinned notice override has no verified source payload")
        proof = {"method": "Every non-generated archive file, including import libraries, matched the exact upstream Git blob SHA-1",
                 "matchedFiles": matched, "pathInVcs": override["path_in_vcs"], "tree": tree["sha"]}
        if metadata:
            proof.update({"method": metadata["method"], "publicationMetadata": metadata, "archiveFileInventory": inventory})
            for filename in override["licenseFiles"]:
                body = evidence_bytes(override, filename, blobs, filename)
                if not notice_name(filename, body):
                    raise RuntimeError("Pinned upstream file is not a notice")
                notices[filename] = body
                origins[filename] = {"kind": "official-immutable-commit-license-bound-to-identical-authored-code", "url": override["evidence"][filename]["url"],
                                     "upstreamGitBlobSha1": blobs[filename]}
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
              "reason": ("Recorded Cargo VCS revision was unavailable in the prior audit and was not retried; official immutable commit has identical authored code and explicitly validated publication metadata differences" if proof and proof.get("publicationMetadata") else
                         "Archive omitted VCS metadata; pinned upstream revision verified against its entire non-generated payload" if proof else "Exact locked archive and recorded upstream revision"),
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
    entry = {"name": package["name"], "version": package["version"], "checksum": package["checksum"], "license": manifest.get("license"),
             "source": url, "notices": sorted(notices), "noticeStatus": "collected" if notices else "unresolved",
             "noticeSha256": {name: digest(body) for name, body in sorted(notices.items())}}
    if proof and proof.get("publicationMetadata"):
        entry["noticeProvenance"] = "identical-authored-code-validated-publication-metadata"
    return entry


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", required=True)
    parser.add_argument("--offline", action="store_true", help="Require exact cached archives and pinned local upstream evidence; perform no network requests")
    parser.add_argument("--archive-cache", action="append", default=[], help="Additional local directory of exact checksum-verified .crate archives")
    args = parser.parse_args()
    global NETWORK_ALLOWED
    NETWORK_ALLOWED = not args.offline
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
            # Revalidate the two alternate publication proofs from exact local archives
            # on every pass; a complete notice cache must not bypass their strict rules.
            override = overrides.get(package["name"] + "@" + package["version"], {})
            if entry.get("noticeProvenance") == "identical-authored-code-validated-publication-metadata" and not override.get("publicationMetadata"):
                raise RuntimeError("Cached publication proof requires its explicit verification rules")
            if complete(entry, package, destination) and not override.get("publicationMetadata"):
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
