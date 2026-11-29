#!/usr/bin/env python3
"""Verified producer/consumer contract for the independently distributed user toolchain."""
import argparse
import hashlib
import json
import os
import pathlib
import re
import subprocess
import tempfile
from host_components import (api, complete_index, download_artifact, install, environment, timestamp, require,
    JOB_NAMES, GROUPS, artifact_base, pins_base, select_artifacts, validate_artifact, component_artifact_names,
    materialize)
from build_recipe import job_recipe

WORKFLOWS = {".github/workflows/dev-toolchain.yml"}
# Keep actual production and verification inputs, not download/monitoring consumers.
RECIPE = (".github/actions/publish-toolchain-shards", "tools/build/component-bundle.py", "tools/dev/host_components.py",
          "tools/dev/toolchain-lock.json", "tools/build/platform_toolchain.py", "tools/build/platform-toolchain.json", "tools/dev/run-without-network.sh", "tools/dev/ai-toolchain.py")
HEX = re.compile(r"[0-9a-f]{64}")
SHA = re.compile(r"[0-9a-f]{40}")

def git(*args):
    return subprocess.check_output(["git",*args],text=True).strip()

def key(group, source="HEAD"):
    require(group in GROUPS,"unknown toolchain group")
    paths = [*RECIPE]
    if group == "android":
        paths += ["android-app"]
    elif group == "rust":
        paths += ["upstream/codex/codex-rs", "upstream/codex/.cargo", "android-app/tools/prepare_android_mxc.py"]
    else:
        paths += ["tools/dev/auxiliary.py","tools/dev/portable_host.py"]
        if group=="node": paths += ["tools/runtime/npm_archive.py","tools/runtime/npm-lock.json","tools/runtime/runtime-lock.json"]
        if group=="llvm": paths += ["tools/build/native_toolchain.py","tools/build/native-toolchain.json"]
        if group=="wheelhouse":
            paths += [".github/ci/requirements.lock","android-app/tools/requirements-ui-visual.txt","upstream/codex/.github/actions/publish-dotslash/requirements.txt"]
        if group=="emulator": paths += ["android-app/tools/device-matrix.json","android-app/tools/device_matrix.py","tools/build/run-emulator.sh",".github/actions/run-emulator"]
        if group=="patcher": paths += [".github/scripts/prepare-android-patcher.sh",".github/scripts/create-android-update-fixture.sh"]
    raw=subprocess.check_output(["git","ls-tree","-r","-z",source,"--",*paths])
    result=[]
    for row in raw.split(b"\0"):
        if not row:
            continue
        meta,path=row.decode().split("\t",1)
        name=pathlib.PurePosixPath(path).name
        common=not path.startswith(("android-app/","upstream/codex/codex-rs/"))
        android=group=="android" and ("/gradle/" in path or name.endswith((".gradle",".gradle.kts")) or
            name in ("gradle.properties","gradle.lockfile","settings.gradle.kts","libs.versions.toml","gradlew","gradlew.bat") or "/buildSrc/" in path)
        rust=group=="rust" and (name in ("Cargo.toml","Cargo.lock","rust-toolchain","rust-toolchain.toml") or
            "/.cargo/" in path or path.endswith("prepare_android_mxc.py"))
        aux=group not in ("android","rust") and (path.startswith("android-app/tools/") or
            (group=="wheelhouse" and path=="upstream/codex/.github/actions/publish-dotslash/requirements.txt"))
        if common and not path.startswith("upstream/codex/") or android or rust or aux:
            result.append([path,meta])
    require(result,"no fingerprint inputs")
    workflow = ".github/workflows/prepare-host-toolchain.yml" if group in ("android", "rust") else ".github/workflows/prepare-aux-toolchain.yml"
    producer = job_recipe(git("show", f"{source}:{workflow}"), group if group in ("android", "rust") else "prepare")
    return hashlib.sha256(json.dumps([group,"linux-x86_64-ubuntu-24.04",producer,sorted(result)],separators=(",",":")).encode()).hexdigest()

def index_name(group,fingerprint):
    return pins_base(group)+"-"+fingerprint

def validate_ids(group,fingerprint,ids):
    pin=index_name(group,fingerprint)
    expected={pin}
    for component in GROUPS[group]:
        expected.update(component_artifact_names(component,ids))
    require(set(ids)==expected and all(type(i) is int and i>0 for i in ids.values()) and
            len(set(ids.values()))==len(ids),"invalid artifact IDs")

def direct_job(run,group):
    attempt=run["run_attempt"]
    index=complete_index(f"actions/runs/{run['id']}/attempts/{attempt}/jobs","jobs",api)
    jobs=[j for j in index if j["name"].rsplit(" / ",1)[-1]==JOB_NAMES[group]
          and j.get("head_sha")==run["head_sha"] and j.get("run_attempt")==attempt
          and j.get("status")=="completed" and j.get("conclusion")=="success"
          and any(s.get("name")=="生成并断网验证独立组件" and s.get("conclusion")=="success" for s in j.get("steps",[]))]
    return jobs[0] if len(jobs)==1 else None

def valid_run(run):
    return (run.get("head_repository") or {}).get("full_name")=="sy220284/111" and run.get("path","").split("@",1)[0] in WORKFLOWS and run.get("event") in ("push","pull_request","workflow_dispatch","workflow_run")

def review(run, group, fingerprint, artifact_ids=None):
    require(valid_run(run),"unexpected host producer repository/workflow")
    job=direct_job(run,group)
    if job is None:
        return None
 
    window=timestamp(job["started_at"]),timestamp(job["completed_at"])
    rows=complete_index(f"actions/runs/{run['id']}/artifacts","artifacts",api)
    try:
        selected=select_artifacts(rows,group,GROUPS[group],index_name(group,fingerprint))
        for name,row in selected.items():
            validate_artifact(name,row,window)
        if artifact_ids is not None and {n:r["id"] for n,r in selected.items()}!=artifact_ids:
            return None
    except ValueError:
        return None
    return selected

def descriptor(group,source,fingerprint,run_id,rows):
    return {"schema":1,"group":group,"source":source,"key":fingerprint,"run":run_id,
            "ids":{name:row["id"] for name,row in rows.items()}}

def ancestor(old,source):
    if subprocess.run(["git","cat-file","-e",old+"^{commit}"],stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL).returncode:
        return False
    rc=subprocess.run(["git","merge-base","--is-ancestor",old,source]).returncode
    require(rc in (0,1),"cannot determine producer ancestry")
    return rc==0

def restore(group,source,fingerprint):
    pin_name=index_name(group,fingerprint)
    current=int(os.environ.get("GITHUB_RUN_ID","0"))
    for page in range(1,11):
        rows=api(f"actions/artifacts?name={pin_name}&per_page=100&page={page}")["artifacts"]
        for row in rows:
            rid=(row.get("workflow_run") or {}).get("id")
            if not rid or rid==current or row.get("expired") or row["name"]!=pin_name:
                continue
            run=api(f"actions/runs/{rid}")
            old=run.get("head_sha","")
            if not valid_run(run) or not SHA.fullmatch(old) or not ancestor(old,source) or key(group,old)!=fingerprint:
                continue
            accepted=review(run,group,fingerprint)
            if accepted is not None and accepted[pin_name]["id"]==row["id"]:
                print(f"复用已断网验收的 {group} 产物：{rid} / {old}",flush=True)
                return descriptor(group,old,fingerprint,rid,accepted)
        if len(rows)<100:
            return None
    raise ValueError("host artifact index exceeds safe scan limit")

def consume(group, record, root, components=None):
    require(record["schema"]==1 and record["group"]==group and SHA.fullmatch(record["source"]) and HEX.fullmatch(record["key"]),"invalid producer descriptor")
    require(record["key"]==key(group),"host build inputs changed")
    require(type(record["run"]) is int and record["run"]>0,"invalid producer run ID")
    validate_ids(group,record["key"],record["ids"])
    run=api(f"actions/runs/{record['run']}")
    current=int(os.environ.get("GITHUB_RUN_ID","0"))
    require(run["id"]==record["run"] and (run.get("head_sha")==record["source"] or
            (record["run"]==current and record["source"]==git("rev-parse","HEAD"))),"producer source mismatch")
    rows=review(run,group,record["key"],record["ids"])
    require(rows is not None,"no successful direct disconnected producer or artifact has expired")
    selected_names=tuple(components or GROUPS[group])
    require(set(selected_names)<=set(GROUPS[group]),"invalid requested components")
    root.mkdir(parents=True,exist_ok=True)
    with tempfile.TemporaryDirectory(dir=root,prefix=".ci-host-") as tmp:
        directory=pathlib.Path(tmp)
        pin_name=index_name(group,record["key"])
        pins=directory/pins_base(group)
        download_artifact(rows[pin_name],pins)
        for name in selected_names:
            pin=(pins/(name+".sha256")).read_text().strip()
            require(HEX.fullmatch(pin),"invalid published manifest pin")
            materialize(name,pins,record["source"],pin,rows,directory/artifact_base(name))
        install(root,directory,directory,record["source"],selected_names)
    return environment(root,selected_names)

def output(name,value):
    with open(os.environ["GITHUB_OUTPUT"],"a") as stream:
        print(name+"="+value,file=stream)

def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("command",choices=("key","restore","emit","consume"))
    p.add_argument("--group",required=True,choices=GROUPS)
    p.add_argument("--source",default="HEAD")
    p.add_argument("--key")
    p.add_argument("--root",type=pathlib.Path)
    p.add_argument("--ids",nargs="*")
    p.add_argument("--shard-ids",default="{}")
    p.add_argument("--components",nargs="+")
    a=p.parse_args()
    source=git("rev-parse",a.source)
    fingerprint=key(a.group,source)
    if a.command=="key":
        print(fingerprint); return
    if a.command=="restore":
        require(a.key==fingerprint,"producer fingerprint changed")
        record=restore(a.group,source,fingerprint)
        output("reused",str(record is not None).lower())
        if record is not None:
            output("descriptor",json.dumps(record,separators=(",",":")))
    elif a.command=="emit":
        require(a.key==fingerprint,"producer fingerprint changed")
        ids=json.loads(a.shard_ids)
        for entry in a.ids or ():
            name,value=entry.split("=",1)
            require(name not in ids,"duplicate published artifact name")
            ids[name]=int(value)
        validate_ids(a.group,fingerprint,ids)
        output("descriptor",json.dumps({"schema":1,"group":a.group,"source":source,"key":fingerprint,
              "run":int(os.environ["GITHUB_RUN_ID"]),"ids":ids},separators=(",",":")))
    else:
        require(a.root is not None,"missing install root")
        record=json.loads(os.environ["HOST_DESCRIPTOR"])
        env=consume(a.group,record,a.root,a.components)
        with open(os.environ["GITHUB_ENV"],"a") as stream:
            for k,v in env.items():
                if k!="PATH":
                    require("\n" not in v and "\r" not in v,"invalid environment value")
                    print(k+"="+v,file=stream)
        inherited=os.environ.get("PATH","").split(os.pathsep)
        with open(os.environ["GITHUB_PATH"],"a") as stream:
            for value in reversed(env["PATH"].split(os.pathsep)):
                if value not in inherited:
                    print(value,file=stream)
        print(json.dumps({k:v for k,v in env.items() if k!="PATH"},indent=2))

if __name__=="__main__":
    main()
