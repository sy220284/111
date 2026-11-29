"""Install and activate the verified 111 development bundles."""
import errno
import fcntl
import importlib.util
import sys
import hashlib
import shutil
import zipfile
from contextlib import contextmanager
from datetime import datetime
import json
import os
import pathlib
import re
import subprocess
import tempfile
import time
HERE = pathlib.Path(__file__).resolve().parent
BUILD = HERE.parent / "build"
sys.path.insert(0, str(BUILD))
from platform_toolchain import ANDROID as ANDROID_PACKAGES, HOST as HOST_TOOLS, PROFILES, android_available, android_path
from transfer_progress import download
LOCK = json.loads((HERE/"toolchain-lock.json").read_text())
spec = importlib.util.spec_from_file_location("component_bundle", BUILD/"component-bundle.py")
bundle = importlib.util.module_from_spec(spec)
spec.loader.exec_module(bundle)
ANDROID = ("jdk", "android-sdk", "gradle")
RUST = ("rust", "cargo")
AUX = ("node","wheelhouse","emulator","llvm","patcher")
GROUPS = {"android":ANDROID,"rust":RUST,**{name:(name,) for name in AUX}}
HOST = ANDROID + RUST + AUX
REPOSITORY = "sy220284/111"
JOB_NAMES = {"android":"111 专用 JDK、Android SDK、Gradle 离线依赖", "rust":"Rust 1.99.1 双 ABI 工具及 Cargo 离线依赖", **{name:"111 辅助组件 · "+name for name in AUX}}
MUTABLE = {"gradle","cargo"}
# Retire only the three formerly valid selections; archived bytes are left intact.
RETIRED = {"bazel", "uv", "pnpm"}

def require(value, message):
    if not value:
        raise ValueError(message)

def selected(root):
    path = root/"host-selection.json"
    if not path.exists():
        return {}
    require(path.is_file() and not path.is_symlink(), "invalid host selection file")
    result = json.loads(path.read_text())
    require(isinstance(result, dict) and set(result) <= set(HOST) | RETIRED, "invalid host selection")
    for name, item in result.items():
        require(re.fullmatch(r"[0-9a-f]{40}",item["head"]) and re.fullmatch(r"[0-9a-f]{64}",item["pin"]), "invalid host pin: "+name)
    retired = sorted(set(result) & RETIRED)
    if retired:
        import sys
        print("Retired 111 host selections: " + ", ".join(retired) + "; active selection will be pruned on install.", file=sys.stderr)
        result = {name: item for name, item in result.items() if name not in RETIRED}
    return result

def path_for(root, name, item):
    return root/"host"/name/item["pin"]

def install(root, directory, pins, head, names, repair=False, sources=None):
    if sources is not None:
        return install_bundles(root,directory,pins,head,names,repair,sources)
    with install_lock(root), tempfile.TemporaryDirectory(dir=root,prefix=".local-parts-") as tmp:
        staged={}
        for name in names:
            require(name in HOST,"invalid component list")
            if (directory/name).is_dir() or (directory/artifact_base(name)).is_dir():
                continue
            base=pins_base(group_for(name))
            candidates=[item for item in pins.iterdir() if item.name==base or
                        re.fullmatch(re.escape(base)+r"-[0-9a-f]{64}",item.name)]
            require(len(candidates)==1 and candidates[0].is_dir(),"missing or ambiguous split manifest directory")
            pin_dir=candidates[0]
            pin=(pin_dir/(name+".sha256")).read_text().strip()
            require(re.fullmatch(r"[0-9a-f]{64}",pin),"invalid published manifest pin")
            folder=pathlib.Path(tmp)/name
            materialize(name,pin_dir,head,pin,None,folder,local=directory)
            staged[name]=folder
            # Raw Actions downloads retain the fingerprint in the pin directory.
            shutil.copyfile(pin_dir/(name+".sha256"),pathlib.Path(tmp)/(name+".sha256"))
        return install_bundles(root,directory,pins,head,names,repair,staged,pathlib.Path(tmp))

def install_bundles(root, directory, pins, head, names, repair=False, sources=None, staged_pins=None):
    require(re.fullmatch(r"[0-9a-f]{40}",head), "expected producer SHA")
    require(set(names) <= set(HOST) and len(set(names)) == len(names), "invalid component list")
    selection = selected(root)
    validated = {}
    for name in names:
        folder = (sources or {}).get(name, directory/name)
        if not folder.is_dir():
            folder = directory/("111-toolchain-"+name)
        pin_file = (staged_pins or pins)/(name+".sha256")
        if not pin_file.is_file():
            pin_file = pins/(name+".sha256")
        if not pin_file.is_file():
            group = group_for(name)
            pin_file = pins/("111-toolchain-"+group+"-manifest-pins")/(name+".sha256")
        pin = pin_file.read_text().strip()
        require(re.fullmatch(r"[0-9a-f]{64}",pin), "invalid component digest")
        manifest = bundle.load_manifest(folder,name,pin)
        require(manifest["head"] == head, "component source mismatch: "+name)
        validated[name] = (folder, {"head":head,"pin":pin})
    for name,(folder,item) in validated.items():
        dest = path_for(root,name,item)
        # Gradle and Cargo intentionally update their caches. Exact original
        # archive validation and native strict/locked dependency checks remain.
        if name in MUTABLE and not repair and selection.get(name)==item and dest.is_dir() and not dest.is_symlink():
            bundle.load(folder,name,item["pin"])
        else:
            require(bundle.install(name,folder,root/"host",item["pin"])==dest, "unexpected install path")
        receipt = root/"host-manifests"/name/(item["pin"]+".json")
        receipt.parent.mkdir(parents=True,exist_ok=True)
        raw=(folder/"manifest.json").read_bytes()
        require(hashlib.sha256(raw).hexdigest()==item["pin"],"manifest changed before receipt")
        fd, filename=tempfile.mkstemp(prefix=".receipt-",dir=receipt.parent)
        try:
            with os.fdopen(fd,"wb") as stream:
                stream.write(raw)
                stream.flush()
                os.fsync(stream.fileno())
            pathlib.Path(filename).replace(receipt)
        finally:
            pathlib.Path(filename).unlink(missing_ok=True)
        selection[name] = item
    root.mkdir(parents=True,exist_ok=True)
    fd, filename = tempfile.mkstemp(prefix=".host-selection-",dir=root)
    path = pathlib.Path(filename)
    try:
        with os.fdopen(fd,"w") as stream:
            json.dump(selection,stream,indent=2,sort_keys=True)
            stream.write("\n")
        path.replace(root/"host-selection.json")
    finally:
        path.unlink(missing_ok=True)
    return {name:str(path_for(root,name,selection[name])) for name in names}

def environment(root,names):
    selection = selected(root)
    require(set(names)<=selection.keys(), "missing 111 components: "+", ".join(sorted(set(names)-selection.keys())))
    for group, members in GROUPS.items():
        require(len({selection[n]["head"] for n in names if n in members})<=1, "do not mix producer commits within "+group)
    paths={n:path_for(root,n,selection[n]) for n in names}
    require(all(p.is_dir() and not p.is_symlink() for p in paths.values()), "component directory missing")
    p=LOCK["project"]
    env={}
    search=[]
    if "jdk" in paths:
        java=paths["jdk"]/"bin/java"
        version=subprocess.check_output([str(java),"-version"],stderr=subprocess.STDOUT,text=True)
        require("Temurin-"+HOST_TOOLS["jdk"]["version"]+" " in version,"JDK version drift")
        env["JAVA_HOME"]=str(paths["jdk"])
        search.append(str(java.parent))
    if "android-sdk" in paths:
        sdk=paths["android-sdk"]
        ndk=android_path(sdk,"ndk")
        for package in PROFILES["developer-android"]:
            require(android_available(android_path(sdk,package),ANDROID_PACKAGES[package]),"SDK package drift: "+package)
        env.update(ANDROID_HOME=str(sdk),ANDROID_SDK_ROOT=str(sdk),ANDROID_NDK_HOME=str(ndk))
        search.append(str(android_path(sdk,"adb")))
    if "gradle" in paths:
        gradle=paths["gradle"]
        require((gradle/"wrapper/dists").is_dir() and (gradle/"caches/modules-2").is_dir(),"Gradle cache incomplete")
        env["GRADLE_USER_HOME"]=str(gradle)
    if "rust" in paths:
        rust=paths["rust"]
        binary=rust/"bin/rustc"
        version=subprocess.check_output([str(binary),"--version"],text=True)
        require(version.split()[1]==p["rust"],"Rust version drift")
        for target in p["rustTargets"]:
            require((rust/"lib/rustlib"/target/"lib").is_dir(),"Rust target missing: "+target)
        env.update(RUSTC=str(binary),RUSTDOC=str(rust/"bin/rustdoc"))
        search.append(str(rust/"bin"))
    if "cargo" in paths:
        cargo=paths["cargo"]
        require((cargo/"git/db").is_dir() and (cargo/"registry").is_dir(),"Cargo cache incomplete")
        env.update(CARGO_HOME=str(cargo),CARGO_NET_OFFLINE="true")
    if "node" in paths:
        node=paths["node"]
        require(subprocess.check_output([str(node/"bin/node"),"--version"],text=True).strip()=="v"+p["hostNode"]["version"],"host Node version drift")
        npm=json.loads((HERE.parent/"runtime/runtime-lock.json").read_text())["runtimeOverrides"]["npm"]
        require(subprocess.check_output([str(node/"bin/node"),str(node/"bin/npm"),"--version"],text=True).strip()==npm,"host npm version drift")
        search.append(str(node/"bin"))
    if "wheelhouse" in paths:
        wheel=paths["wheelhouse"]
        python=wheel/"python/bin/python3"
        require(subprocess.check_output([str(python),"-c","import platform; print(platform.python_version())"],text=True).strip()==HOST_TOOLS["python"]["version"],"host Python version drift")
        env["CODEX_HOST_PYTHON"]=str(python)
        search.append(str(python.parent))
        require((wheel/"requirements.lock").is_file() and any(wheel.glob("*.whl")), "wheelhouse incomplete")
        env["CODEX_WHEELHOUSE"]=str(wheel)
    if "emulator" in paths:
        sdk=paths["emulator"]
        for package in PROFILES["developer-emulator"]:
            require(android_available(android_path(sdk,package),ANDROID_PACKAGES[package]),"Emulator package drift: "+package)
        env["CODEX_EMULATOR_SDK"]=str(sdk)
    if "llvm" in paths:
        llvm=paths["llvm"]
        require((llvm/"bin/clang").is_file() and (llvm/"lib/libclang.so").is_file(),"LLVM bundle incomplete")
        env.update(LLVM_HOME=str(llvm),LIBCLANG_PATH=str(llvm/"lib"),LD_LIBRARY_PATH=str(llvm/"lib")+os.pathsep+os.environ.get("LD_LIBRARY_PATH",""))
        search.append(str(llvm/"bin"))
    if "patcher" in paths:
        patcher=paths["patcher"]
        for file, digest in (("hdiffpatch_v"+p["hdiffpatch"]+"_sdk_android_hpatchz.zip",p["hdiffpatchAndroidSha256"]),
                             ("hdiffpatch_v"+p["hdiffpatch"]+"_bin_linux64.zip",p["hdiffpatchLinuxSha256"])):
            require(bundle.digest(patcher/file)==digest,"HDiffPatch archive digest mismatch")
        env["CODEX_PATCHER_HOME"]=str(patcher)
    env["PATH"]=os.pathsep.join(search+[os.environ.get("PATH","")])
    return env

def api(endpoint):
    return json.loads(subprocess.check_output(["gh","api","repos/"+REPOSITORY+"/"+endpoint],text=True))

def complete_index(endpoint, field, request=None):
    """Read a bounded, consistent paginated index; producers may upload concurrently."""
    request=request or api
    separator="&" if "?" in endpoint else "?"
    for attempt in range(4):
        items=[]
        expected=None
        consistent=True
        for page in range(1,11):
            response=request(f"{endpoint}{separator}per_page=100&page={page}")
            total=response["total_count"]
            batch=response[field]
            require(type(total) is int and 0<=total<=1000 and isinstance(batch,list),
                    "invalid or oversized "+field+" index")
            if expected is None:
                expected=total
            if total!=expected or len(batch)!=min(100,max(0,expected-len(items))):
                consistent=False
                break
            items.extend(batch)
            if len(items)==expected:
                ids=[item.get("id") for item in items]
                if all(type(i) is int and i>0 for i in ids) and len(set(ids))==len(ids):
                    return items
                consistent=False
                break
        if not consistent and attempt<3:
            time.sleep(2**attempt)
    raise ValueError("incomplete or unstable "+field+" index")

def timestamp(value):
    return datetime.fromisoformat(value.replace("Z","+00:00"))

def group_for(name):
    return next(group for group,components in GROUPS.items() if name in components)

def reviewed_artifacts(run_id, names):
    require(type(run_id) is int and run_id>0,"invalid producer run ID")
    run=api(f"actions/runs/{run_id}")
    require(run["id"]==run_id and (run.get("head_repository") or {}).get("full_name")==REPOSITORY
            and run["path"].split("@",1)[0] in (".github/workflows/dev-toolchain.yml",".github/workflows/ci.yml",".github/workflows/build-native-codex.yml",".github/workflows/release.yml"),
            "unexpected producer workflow")
    require(run["status"]=="completed","producer run has not finished")
    head=run["head_sha"]
    require(re.fullmatch(r"[0-9a-f]{40}",head),"invalid producer source")
    attempt=run["run_attempt"]
    jobs=complete_index(f"actions/runs/{run_id}/attempts/{attempt}/jobs","jobs")
    groups={group_for(n) for n in names}
    producers={}
    for group in groups:
        rows=[j for j in jobs if j["name"].rsplit(" / ",1)[-1]==JOB_NAMES[group] and j.get("run_attempt")==attempt and j.get("head_sha")==head]
        require(len(rows)==1 and rows[0]["conclusion"]=="success" and rows[0]["status"]=="completed",
                "selected component producer not accepted: "+group)
        producers[group]=rows[0]
    artifacts=complete_index(f"actions/runs/{run_id}/artifacts","artifacts")
    result={}
    for group in groups:
        component_names=[n for n in names if group_for(n)==group]
        selected=select_artifacts(artifacts,group,component_names)
        producer=producers[group]
        if any(artifact_base(n) not in selected for n in component_names):
            require(any(step.get("name")=="生成并断网验证独立组件" and step.get("conclusion")=="success"
                        for step in producer.get("steps",[])), "shards lack disconnected producer validation: "+group)
        window=timestamp(producer["started_at"]),timestamp(producer["completed_at"])
        for name,row in selected.items():
            validate_artifact(name,row,window)
            result[name]=row
    return head,result

def artifact_base(component):
    return "111-toolchain-"+component

def pins_base(group):
    return artifact_base(group)+"-manifest-pins"

def part_artifact(component, index):
    return f"{artifact_base(component)}-part-{index:03d}"

def component_artifact_names(component, names):
    names=tuple(names)
    base=artifact_base(component)
    shards=sorted(n for n in names if re.fullmatch(re.escape(base)+r"-part-[0-9]{3}",n))
    if base in names:
        require(not shards,"mixed whole and split artifacts: "+component)
        return [base]
    require(1<=len(shards)<=100 and shards==[part_artifact(component,i) for i in range(len(shards))],
            "missing or unordered shard artifacts: "+component)
    return shards

def select_artifacts(artifacts, group, components, pin_name=None):
    base=pins_base(group)
    pins=[row for row in artifacts if (row["name"]==pin_name if pin_name else
          row["name"]==base or re.fullmatch(re.escape(base)+r"-[0-9a-f]{64}",row["name"]))]
    require(len(pins)==1,"missing or ambiguous artifact: "+base)
    result={pin_name or base:pins[0]}
    for component in components:
        for name in component_artifact_names(component,[row["name"] for row in artifacts]):
            matches=[row for row in artifacts if row["name"]==name]
            require(len(matches)==1,"duplicate artifact: "+name)
            result[name]=matches[0]
    return result

def validate_artifact(name,row,window):
    start,end=window
    require(not row["expired"] and type(row["id"]) is int and row["id"]>0 and row["size_in_bytes"]>0 and
            re.fullmatch(r"sha256:[0-9a-f]{64}",row.get("digest") or "") and
            start<=timestamp(row["created_at"])<=end,
            "artifact is expired, unverified or from another attempt: "+name)
    if re.search(r"-part-[0-9]{3}$",name):
        require(row["size_in_bytes"]<=512*1024**2,"artifact exceeds shard transport limit: "+name)

def download_artifact(row,destination, expected=None):
    destination.mkdir(parents=True,exist_ok=False)
    archive=destination.parent/(destination.name+".zip")
    try:
        download(f"repos/{REPOSITORY}/actions/artifacts/{row['id']}/zip", archive, row["size_in_bytes"])
        require(archive.stat().st_size==row["size_in_bytes"] and bundle.digest(archive)==row["digest"][7:],
                "artifact ZIP digest mismatch: "+row["name"])
        print(f"Verifying and extracting {row['name']}", file=sys.stderr, flush=True)
        with zipfile.ZipFile(archive) as zipped:
            files=zipped.infolist()
            require(len(files)<=105 and sum(i.file_size for i in files)<=32*1024**3,"artifact exceeds bounds")
            if expected is not None:
                require([info.filename for info in files]==[expected["name"]] and
                        files[0].file_size==expected["size"], "shard contains unexpected data: "+row["name"])
            seen=set()
            for info in files:
                name=info.filename
                require(re.fullmatch(r"(?:manifest\.json|payload\.\d{3}|[a-z-]+\.(?:sha256|manifest\.json)|baseline-status)",name)
                        and not info.is_dir() and name not in seen,"unexpected artifact entry: "+name)
                seen.add(name)
                with zipped.open(info) as source,(destination/name).open("wb") as target:
                    copied = 0
                    next_log = time.monotonic() + 15
                    while chunk := source.read(1024**2):
                        target.write(chunk)
                        copied += len(chunk)
                        if time.monotonic() >= next_log:
                            print(f"Extracting {name}: {copied}/{info.file_size} bytes", file=sys.stderr, flush=True)
                            next_log = time.monotonic() + 15
                print(f"Extracted {name}: {info.file_size} bytes", file=sys.stderr, flush=True)
    finally:
        archive.unlink(missing_ok=True)

def verified_manifest(path,component,pin,head):
    require(path.is_file() and not path.is_symlink(),"missing split component manifest: "+component)
    raw=path.read_bytes()
    require(hashlib.sha256(raw).hexdigest()==pin,"manifest digest mismatch")
    manifest=json.loads(raw)
    require(manifest["repository"]==REPOSITORY and manifest["schema"]==1 and
            manifest["component"]==component and manifest["head"]==head,"component source mismatch: "+component)
    parts=manifest["parts"]
    require(1<=len(parts)<=100,"invalid manifest shard count")
    for index,part in enumerate(parts):
        require(part["name"]==f"payload.{index:03d}" and type(part["size"]) is int and
                0<part["size"]<=bundle.PART_SIZE and re.fullmatch(r"[0-9a-f]{64}",part["sha256"]),"invalid manifest shard")
    return raw,parts

def verified_part(file,spec):
    return (not file.is_symlink() and file.is_file() and file.stat().st_size==spec["size"]
            and bundle.digest(file)==spec["sha256"])

def materialize(component,pins,head,pin,rows,destination,local=None):
    """Keep component layout identical for split, archived and legacy installs."""
    if local is None:
        names=component_artifact_names(component,rows)
        if names==[artifact_base(component)]:
            download_artifact(rows[names[0]],destination)
            return
    raw,parts=verified_manifest(pins/(component+".manifest.json"),component,pin,head)
    expected=[part_artifact(component,i) for i in range(len(parts))]
    if local is None:
        require(expected==names,"artifact shard set does not match manifest: "+component)
    destination.mkdir(parents=True,exist_ok=True)
    require(not destination.is_symlink(),"unsafe shard staging directory")
    for name,spec in zip(expected,parts,strict=True):
        target=destination/spec["name"]
        if verified_part(target,spec):
            continue
        with tempfile.TemporaryDirectory(dir=destination.parent,prefix=".part-") as tmp:
            if local is None:
                incoming=pathlib.Path(tmp)/name
                download_artifact(rows[name],incoming,spec)
            else:
                incoming=local/name
            source=incoming/spec["name"]
            require(not incoming.is_symlink() and verified_part(source,spec),"corrupt part: "+name)
            if local is None:
                source.replace(target)
            else:
                candidate=pathlib.Path(tmp)/spec["name"]
                try:
                    os.link(source,candidate,follow_symlinks=False)
                except OSError as error:
                    if error.errno!=errno.EXDEV:
                        raise
                    shutil.copyfile(source,candidate)
                candidate.replace(target)
    manifest_path=destination/"manifest.json"
    require(not manifest_path.is_symlink(),"unsafe staged manifest")
    manifest_path.write_bytes(raw)
    bundle.load_manifest(destination,component,pin)

@contextmanager
def install_lock(root):
    root.mkdir(parents=True,exist_ok=True)
    fd=os.open(root/".host-install.lock",os.O_CREAT|os.O_RDWR|os.O_NOFOLLOW,0o600)
    with os.fdopen(fd,"rb") as lock:
        fcntl.flock(lock,fcntl.LOCK_EX)
        yield

def reusable(root,name,head,pin):
    item=selected(root).get(name)
    if item!={"head":head,"pin":pin}:
        return False
    manifest=root/"host-manifests"/name/(pin+".json")
    dest=path_for(root,name,item)
    if not manifest.is_file() or manifest.is_symlink() or not dest.is_dir() or dest.is_symlink():
        return False
    raw=manifest.read_bytes()
    if hashlib.sha256(raw).hexdigest()!=pin:
        return False
    verified=json.loads(raw)
    require(verified["component"]==name and verified["head"]==head and verified["repository"]==REPOSITORY,"receipt identity mismatch")
    if name in MUTABLE:
        return True
    return bundle.verified_tree(dest,verified)

def object_path(root,name,pin):
    require(name in HOST and re.fullmatch(r"[0-9a-f]{64}",pin),"invalid object identity")
    return root/"host-objects"/name/pin

def cache_downloaded_object(root,name,pin,head,downloaded):
    """Keep verified original parts separate from all build-owned writable paths.
    The published manifest pin is the trust root; a local index never grants trust."""
    dest=object_path(root,name,pin)
    manifest=bundle.load(downloaded,name,pin)
    require(manifest["head"]==head,"cached producer mismatch")
    dest.parent.mkdir(parents=True,exist_ok=True)
    require(not dest.exists() and not dest.is_symlink(),"object already exists")
    downloaded.rename(dest)  # same filesystem, publish only after complete verification
    return dest

def install_run(root,run_id,names,repair=False):
    require(set(names)<=set(HOST) and len(set(names))==len(names),"invalid components")
    head,rows=reviewed_artifacts(run_id,names)
    root.mkdir(parents=True,exist_ok=True)
    with install_lock(root), tempfile.TemporaryDirectory(prefix=".host-download-",dir=root) as tmp:
        directory=pathlib.Path(tmp)
        for group in sorted({group_for(n) for n in names}):
            name="111-toolchain-"+group+"-manifest-pins"
            download_artifact(rows[name],directory/name)
        pending=[]
        sources={}
        for name in names:
            pin_file=directory/("111-toolchain-"+group_for(name)+"-manifest-pins")/(name+".sha256")
            pin=pin_file.read_text().strip()
            require(re.fullmatch(r"[0-9a-f]{64}",pin),"invalid published manifest pin")
            if repair or not reusable(root,name,head,pin):
                artifact="111-toolchain-"+name
                cached=object_path(root,name,pin)
                if cached.exists() or cached.is_symlink():
                    require(cached.is_dir() and not cached.is_symlink(),"unsafe cached object")
                    if repair:
                        # A repair uses the intact local original first; corrupted
                        # objects are replaced only using the reviewed producer.
                        try:
                            require(bundle.load(cached,name,pin)["head"]==head,"cached producer mismatch")
                        except (OSError,ValueError,KeyError):
                            shutil.rmtree(cached)
                if not cached.exists():
                    partial=(directory/artifact if artifact in rows else
                             cached.parent/(".partial-"+pin))
                    materialize(name,pin_file.parent,head,pin,rows,partial)
                    cached=cache_downloaded_object(root,name,pin,head,partial)
                sources[name]=cached
                pending.append(name)
        if pending:
            install(root,directory,directory,head,pending,repair,sources=sources)
    selection=selected(root)
    return {name:str(path_for(root,name,selection[name])) for name in names}


def export_run(run_id, destination, names):
    """Preserve original verified bundles and pins outside expiring Actions storage."""
    require(not destination.exists() and not destination.is_symlink(), "archive destination already exists")
    require(set(names)<=set(HOST) and len(set(names))==len(names), "invalid components")
    head, rows=reviewed_artifacts(run_id,names)
    destination.parent.mkdir(parents=True,exist_ok=True)
    with tempfile.TemporaryDirectory(prefix=".archive-",dir=destination.parent) as tmp:
        stage=pathlib.Path(tmp)/"archive"
        stage.mkdir()
        for group in sorted({group_for(n) for n in names}):
            key=pins_base(group)
            download_artifact(rows[key],stage/key)
        pins={}
        for name in names:
            pin_dir=stage/pins_base(group_for(name))
            pin=(pin_dir/(name+".sha256")).read_text().strip()
            require(re.fullmatch(r"[0-9a-f]{64}",pin),"invalid published manifest pin")
            folder=stage/artifact_base(name)
            materialize(name,pin_dir,head,pin,rows,folder)
            manifest=bundle.load(folder,name,pin)
            require(manifest["head"]==head,"archive producer mismatch")
            pins[name]=pin
        record={"schema":1,"repository":REPOSITORY,"run":run_id,"head":head,"components":pins,
                "artifacts":{n:{"id":r["id"],"digest":r["digest"]} for n,r in sorted(rows.items())}}
        (stage/"archive-index.json").write_text(json.dumps(record,indent=2,sort_keys=True)+"\n")
        stage.rename(destination)
    return {"directory":str(destination),"sourceSha":head,"indexSha256":bundle.digest(destination/"archive-index.json"),"components":pins}
