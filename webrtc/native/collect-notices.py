#!/usr/bin/env python3
"""Collect exact locked registry copyright notices without invoking a compiler.
Run through the session's managed nativekit-task wrapper. No code is built or executed.
"""
import argparse, hashlib, io, json, pathlib, tarfile, tomllib, urllib.request, urllib.error
p=argparse.ArgumentParser();p.add_argument("--output",required=True);a=p.parse_args()
root=pathlib.Path(__file__).resolve().parent;out=pathlib.Path(a.output);out.mkdir(parents=True,exist_ok=True)
lock=tomllib.loads((root/"Cargo.lock").read_text());inventory=[]
for package in lock["package"]:
    if not package.get("source","").startswith("registry+"):continue
    name=package["name"];version=package["version"];url=f"https://crates.io/api/v1/crates/{name}/{version}/download"
    cached=out/f"{name}-{version}"/"package.json"
    if cached.is_file():
        entry=json.loads(cached.read_text())
        if entry.get("checksum")==package["checksum"]:inventory.append(entry);continue
    data=urllib.request.urlopen(url,timeout=120).read()
    if hashlib.sha256(data).hexdigest()!=package["checksum"]:raise RuntimeError(f"Checksum mismatch: {name}-{version}")
    destination=out/f"{name}-{version}";destination.mkdir(exist_ok=True);notices=[];manifest=None;vcs=None
    with tarfile.open(fileobj=io.BytesIO(data)) as archive:
        for member in archive.getmembers():
            parts=pathlib.PurePosixPath(member.name).parts[1:]
            if not member.isfile() or not parts or ".." in parts:continue
            if parts==("Cargo.toml",):manifest=tomllib.loads(archive.extractfile(member).read().decode())
            if parts==(".cargo_vcs_info.json",):vcs=json.loads(archive.extractfile(member).read())
            if pathlib.PurePosixPath(member.name).name.upper().startswith(("LICENSE","LICENCE","COPYING","NOTICE","PATENTS")):
                target=destination.joinpath(*parts);target.parent.mkdir(parents=True,exist_ok=True);target.write_bytes(archive.extractfile(member).read());notices.append("/".join(parts))
    if manifest and not notices and vcs:
        repository=manifest["package"].get("repository","").removesuffix(".git");sha=vcs.get("git",{}).get("sha1")
        if repository.startswith("https://github.com/") and sha:
            repo=repository.removeprefix("https://github.com/").split("/")[:2]
            for filename in ("LICENSE","LICENSE-MIT","LICENSE-APACHE","LICENSE.md","LICENSE.txt","LICENCE","COPYING"):
                origin="https://raw.githubusercontent.com/"+"/".join(repo)+"/"+sha+"/"+filename
                try:notice=urllib.request.urlopen(origin,timeout=60).read()
                except urllib.error.HTTPError as error:
                    if error.code==404:continue
                    raise
                (destination/filename).write_bytes(notice);notices.append(filename)
            if not notices:
                try:tree=json.load(urllib.request.urlopen("https://api.github.com/repos/"+"/".join(repo)+"/git/trees/"+sha+"?recursive=1",timeout=60))
                except urllib.error.HTTPError as error:
                    if error.code not in (404,422):raise
                    tree={}
                paths=[entry["path"] for entry in tree.get("tree",[]) if entry.get("type")=="blob" and any(part.upper().startswith(("LICENSE","LICENCE","COPYING","NOTICE")) for part in pathlib.PurePosixPath(entry["path"]).parts) and ".." not in pathlib.PurePosixPath(entry["path"]).parts]
                for filename in paths[:32]:
                    notice=urllib.request.urlopen("https://raw.githubusercontent.com/"+"/".join(repo)+"/"+sha+"/"+filename,timeout=60).read()
                    if len(notice)>1024*1024:raise RuntimeError("Oversize license notice")
                    target=destination/filename;target.parent.mkdir(parents=True,exist_ok=True);target.write_bytes(notice);notices.append(filename)
            if notices:(destination/"SOURCE.json").write_text(json.dumps({"repository":repository,"revision":sha,"reason":"Registry archive omitted workspace license; exact recorded upstream revision used"},indent=2)+"\n")
    if not manifest:raise RuntimeError(f"Missing source manifest: {name}-{version}")
    if not notices:
        (destination/"UNRESOLVED.json").write_text(json.dumps({"reason":"Registry archive omitted license files and recorded upstream revision did not expose corresponding files","licenseDeclaration":manifest["package"].get("license"),"authors":manifest["package"].get("authors"),"repository":manifest["package"].get("repository"),"vcs":vcs,"source":url,"checksum":package["checksum"]},indent=2)+"\n")
    entry={"name":name,"version":version,"checksum":package["checksum"],"license":manifest["package"].get("license"),"source":url,"notices":notices,"noticeStatus":"collected" if notices else "unresolved"}
    inventory.append(entry);cached.write_text(json.dumps(entry,indent=2)+"\n")
(out/"dependencies.json").write_text(json.dumps(inventory,indent=2)+"\n")
unresolved=[entry for entry in inventory if not entry["notices"]]
(out/"unresolved-notices.json").write_text(json.dumps(unresolved,indent=2)+"\n")
print(f"Inventoried {len(inventory)} exact locked dependencies; {len(unresolved)} unresolved upstream notice sets")
if unresolved:raise SystemExit(1)
