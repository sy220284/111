import pathlib
import tempfile
import unittest
from unittest.mock import patch
from host_components import complete_index, bundle, install, selected, reviewed_artifacts, reusable, object_path, cache_downloaded_object

class HostComponentTests(unittest.TestCase):
    def test_retired_components_are_not_installable_and_legacy_selection_is_pruned(self):
        import json
        from host_components import GROUPS, HOST
        from contextlib import redirect_stderr
        import io
        self.assertEqual(set(GROUPS), {"android", "rust", "node", "wheelhouse", "emulator", "llvm", "patcher"})
        self.assertEqual(set(HOST), {"jdk", "android-sdk", "gradle", "rust", "cargo", "node", "wheelhouse", "emulator", "llvm", "patcher"})
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            receipt = {"head": "a"*40, "pin": "b"*64}
            selection = root/"host-selection.json"
            selection.write_text(json.dumps({name: receipt for name in ("cargo", "bazel", "uv", "pnpm")}))
            with redirect_stderr(io.StringIO()) as notice:
                self.assertEqual(selected(root), {"cargo": receipt})
            self.assertIn("Retired 111 host selections", notice.getvalue())
            for name in ("bazel", "uv", "pnpm"):
                with self.assertRaisesRegex(ValueError, "invalid component list"):
                    install(root, root, root, "a"*40, [name])
            selection.write_text(json.dumps({"unknown": receipt}))
            with self.assertRaisesRegex(ValueError, "invalid host selection"):
                selected(root)

    def test_exact_source_and_cache_reuse(self):
        with tempfile.TemporaryDirectory() as tmp:
            root=pathlib.Path(tmp)
            src=root/"source"
            src.mkdir()
            (src/"dependency").write_text("verified")
            bundles=root/"bundles"
            bundles.mkdir()
            pins=root/"pins"
            pins.mkdir()
            head="a"*40
            pin=bundle.pack("cargo",src,bundles/"cargo",head)
            (pins/"cargo.sha256").write_text(pin)
            target=root/"install"
            with self.assertRaisesRegex(ValueError,"source mismatch"):
                install(target,bundles,pins,"b"*40,["cargo"])
            paths=install(target,bundles,pins,head,["cargo"])
            dep=pathlib.Path(paths["cargo"])/"dependency"
            self.assertEqual(dep.read_text(),"verified")
            dep.write_text("updated")
            self.assertEqual(install(target,bundles,pins,head,["cargo"]),paths)
            self.assertEqual(dep.read_text(),"updated")
            install(target,bundles,pins,head,["cargo"],repair=True)
            self.assertEqual(dep.read_text(),"verified")
            self.assertEqual(selected(target)["cargo"],{"head":head,"pin":pin})
            self.assertTrue(reusable(target,"cargo",head,pin))
            (pins/"cargo.sha256").write_text("c"*64)
            with self.assertRaisesRegex(ValueError,"manifest digest mismatch"):
                install(target,bundles,pins,head,["cargo"])
    def test_content_addressed_archive_remains_separate_from_working_copy(self):
        with tempfile.TemporaryDirectory() as tmp:
            root=pathlib.Path(tmp)
            source=root/"source"
            source.mkdir()
            (source/"dependency").write_bytes(b"verified"*10000)
            downloaded=root/"downloaded"
            head="a"*40
            pin=bundle.pack("cargo",source,downloaded,head)
            cached=cache_downloaded_object(root,"cargo",pin,head,downloaded)
            self.assertEqual(cached,object_path(root,"cargo",pin))
            self.assertFalse(downloaded.exists())
            pins=root/"pins"
            pins.mkdir()
            (pins/"cargo.sha256").write_text(pin)
            paths=install(root,root,pins,head,["cargo"],sources={"cargo":cached})
            dep=pathlib.Path(paths["cargo"])/"dependency"
            dep.write_text("working state")
            self.assertEqual(bundle.load(cached,"cargo",pin)["head"],head)
            install(root,root,pins,head,["cargo"],repair=True,sources={"cargo":cached})
            self.assertEqual(dep.read_bytes(),b"verified"*10000)
            part=next(cached.glob("payload.*"))
            raw=bytearray(part.read_bytes())
            raw[len(raw)//2]^=1
            part.write_bytes(raw)
            with self.assertRaisesRegex(ValueError,"corrupt part"):
                install(root,root,pins,head,["cargo"],repair=True,sources={"cargo":cached})

    def test_stream_verification_checks_whole_archive_and_each_part(self):
        import hashlib
        import io
        import json
        with tempfile.TemporaryDirectory() as tmp:
            folder=pathlib.Path(tmp)
            source=folder/"source"
            source.mkdir()
            (source/"data").write_bytes(bytes(range(256))*4096)
            packed=folder/"packed"
            with patch.object(bundle,"PART_SIZE",1024):
                pin=bundle.pack("jdk",source,packed,"a"*40)
                manifest=bundle.load_manifest(packed,"jdk",pin)
                self.assertGreater(len(manifest["parts"]),1)
                sink=io.BytesIO()
                bundle.verify_stream(packed,manifest,sink)
                self.assertEqual(hashlib.sha256(sink.getvalue()).hexdigest(),manifest["archiveSha256"])
                manifest["archiveSha256"]="0"*64
                with self.assertRaisesRegex(ValueError,"archive digest mismatch"):
                    bundle.verify_stream(packed,manifest)

    def test_complete_index_reads_every_page_and_retries_concurrent_upload(self):
        first=[{"id":i} for i in range(1,101)]
        second=[{"id":101},{"id":102}]
        with patch("host_components.time.sleep") as sleep, patch("host_components.api",side_effect=[
            {"total_count":101,"artifacts":first},
            {"total_count":102,"artifacts":second},
            {"total_count":102,"artifacts":first},
            {"total_count":102,"artifacts":second},
        ]) as request:
            self.assertEqual(len(complete_index("actions/runs/7/artifacts","artifacts")),102)
            self.assertEqual(request.call_count,4)
            sleep.assert_called_once_with(1)
        with patch("host_components.time.sleep"), patch("host_components.api",return_value={
            "total_count":2,"artifacts":[{"id":1},{"id":1}]
        }):
            with self.assertRaisesRegex(ValueError,"unstable"):
                complete_index("actions/runs/7/artifacts","artifacts")

    def test_remote_producer_requires_actual_success_and_matching_attempt(self):
        head="a"*40
        run={"id":7,"head_repository":{"full_name":"sy220284/111"},"path":".github/workflows/dev-toolchain.yml","head_sha":head,"status":"completed","run_attempt":2}
        job={"id":123,"name":"111 专用 JDK、Android SDK、Gradle 离线依赖","head_sha":head,"run_attempt":2,"status":"completed","conclusion":"success","started_at":"2026-11-26T00:00:00Z","completed_at":"2026-11-26T00:05:00Z"}
        rows=[{"name":n,"id":i+1,"size_in_bytes":100,"digest":"sha256:"+"b"*64,"expired":False,"created_at":"2026-11-26T00:03:00Z"} for i,n in enumerate(("111-toolchain-jdk","111-toolchain-android-manifest-pins"))]
        responses=[run,{"total_count":1,"jobs":[job]},{"total_count":2,"artifacts":rows}]
        with patch("host_components.api",side_effect=responses):
            self.assertEqual(reviewed_artifacts(7,["jdk"])[0],head)
        rows[0]["created_at"]="2026-11-25T23:59:00Z"
        with patch("host_components.api",side_effect=responses):
            with self.assertRaisesRegex(ValueError,"another attempt"):
                reviewed_artifacts(7,["jdk"])
        job["conclusion"]="failure"
        with patch("host_components.api",side_effect=responses):
            with self.assertRaisesRegex(ValueError,"not accepted"):
                reviewed_artifacts(7,["jdk"])
    def test_sharded_download_resumes_and_installs_from_the_same_verified_parts(self):
        import os
        import shutil
        from host_components import materialize, part_artifact, pins_base
        with tempfile.TemporaryDirectory() as tmp:
            root=pathlib.Path(tmp)
            source=root/"source"
            source.mkdir()
            payload=os.urandom(4096)
            (source/"kernel").write_bytes(payload)
            packed=root/"packed"
            head="b"*40
            with patch.object(bundle,"PART_SIZE",1024):
                pin=bundle.pack("emulator",source,packed,head)
                manifest=bundle.load_manifest(packed,"emulator",pin)
                pins=root/(pins_base("emulator")+"-"+"a"*64)
                pins.mkdir()
                shutil.copyfile(packed/"manifest.json",pins/"emulator.manifest.json")
                (pins/"emulator.sha256").write_text(pin)
                rows={}
                for i,spec in enumerate(manifest["parts"]):
                    name=part_artifact("emulator",i)
                    rows[name]=name
                    (root/name).mkdir()
                    shutil.copyfile(packed/spec["name"],root/name/spec["name"])
                requested=[]
                def fetch(row,dest,spec):
                    requested.append(row)
                    if len(requested)==2:
                        raise OSError("interrupted transfer")
                    dest.mkdir()
                    shutil.copyfile(root/row/spec["name"],dest/spec["name"])

                resumed=root/"resume"
                with patch("host_components.download_artifact",side_effect=fetch):
                    with self.assertRaisesRegex(OSError,"interrupted"):
                        materialize("emulator",pins,head,pin,rows,resumed)
                    materialize("emulator",pins,head,pin,rows,resumed)
                    self.assertEqual(requested.count(part_artifact("emulator",0)),1)
                    self.assertEqual(requested.count(part_artifact("emulator",1)),2)
                    (resumed/"payload.000").write_bytes(b"corrupt")
                    materialize("emulator",pins,head,pin,rows,resumed)
                    self.assertEqual(requested.count(part_artifact("emulator",0)),2)
                    with self.assertRaisesRegex(ValueError,"does not match manifest"):
                        materialize("emulator",pins,head,pin,dict(list(rows.items())[:-1]),root/"missing")
                targets=install(root/"installed",root,root,head,["emulator"])
                self.assertEqual((pathlib.Path(targets["emulator"])/"kernel").read_bytes(),payload)

    def test_single_shard_zip_checks_metadata_and_payload_shape(self):
        import zipfile
        import shutil
        from host_components import download_artifact
        with tempfile.TemporaryDirectory() as tmp:
            root=pathlib.Path(tmp)
            archive=root/"input.zip"
            with zipfile.ZipFile(archive,"w") as z:
                z.writestr("payload.000",b"test")
            row={"name":"111-toolchain-emulator-part-000","id":1,
                 "size_in_bytes":archive.stat().st_size,"digest":"sha256:"+bundle.digest(archive)}
            with patch("host_components.download",side_effect=lambda endpoint,dest,size: shutil.copyfile(archive,dest)):
                download_artifact(row,root/"good",{"name":"payload.000","size":4})
                self.assertEqual((root/"good/payload.000").read_bytes(),b"test")
                with self.assertRaisesRegex(ValueError,"unexpected data"):
                    download_artifact(row,root/"wrong",{"name":"payload.001","size":4})
                row["digest"]="sha256:"+"0"*64
                with self.assertRaisesRegex(ValueError,"ZIP digest mismatch"):
                    download_artifact(row,root/"untrusted",{"name":"payload.000","size":4})

    def test_shard_names_reject_mixed_or_gapped_artifacts(self):
        from host_components import component_artifact_names, validate_artifact
        names=[f"111-toolchain-emulator-part-{i:03}" for i in range(3)]
        self.assertEqual(component_artifact_names("emulator",reversed(names)),names)
        with self.assertRaisesRegex(ValueError,"mixed whole and split"):
            component_artifact_names("emulator",names+["111-toolchain-emulator"])
        with self.assertRaisesRegex(ValueError,"missing or unordered"):
            component_artifact_names("emulator",names[::2])
        from host_components import timestamp
        now=timestamp("2026-11-26T00:00:00Z")
        row={"id":1,"size_in_bytes":512*1024**2+1,"digest":"sha256:"+"a"*64,
             "created_at":"2026-11-26T00:00:00Z","expired":False}
        with self.assertRaisesRegex(ValueError,"transport limit"):
            validate_artifact(names[0],row,(now,now))

    @unittest.skipUnless(__import__("shutil").which("node"), "Node is required for the upload action")
    def test_upload_action_uses_one_zip_per_part_and_collects_immutable_ids(self):
        import json
        import os
        import subprocess
        uploader=pathlib.Path(__file__).resolve().parents[2]/".github/actions/publish-toolchain-shards/uploader/index.js"
        with tempfile.TemporaryDirectory() as tmp:
            root=pathlib.Path(tmp)
            fake=root/".toolchain-upload-action/dist/upload/index.js"
            fake.parent.mkdir(parents=True)
            fake.write_text(r"""
const fs=require('node:fs')
const e=process.env
if(e.INPUT_ARCHIVE!=='true'||e['INPUT_COMPRESSION-LEVEL']!=='0')process.exit(7)
let index=Number(e.INPUT_NAME.slice(-3))
let payload=fs.readFileSync(e.INPUT_PATH,'utf8')
if(payload!==String(index))process.exit(8)
fs.appendFileSync(e.GITHUB_OUTPUT,'artifact-id<<delimiter\n'+String(index+280)+'\ndelimiter\n')
""")
            folder=root/"emulator"
            folder.mkdir()
            parts=[]
            for index in range(3):
                filename=f"payload.{index:03}"
                (folder/filename).write_text(str(index))
                parts.append({"name":filename,"size":1})
            (folder/"manifest.json").write_text(json.dumps({"schema":1,"component":"emulator","parts":parts}))
            output=root/"output"
            env={**os.environ,"GITHUB_WORKSPACE":tmp,"RUNNER_TEMP":tmp,"GITHUB_OUTPUT":str(output),
                 "TOOLCHAIN_COMPONENTS":"emulator","TOOLCHAIN_BUNDLES":tmp}
            subprocess.run(["node",str(uploader)],env=env,check=True)
            self.assertEqual(json.loads(output.read_text().split("=",1)[1]),
                             {f"111-toolchain-emulator-part-{i:03}":280+i for i in range(3)})
            output.unlink()
            (folder/"payload.001").write_text("changed")
            failure=subprocess.run(["node",str(uploader)],env=env,capture_output=True,text=True)
            self.assertNotEqual(failure.returncode,0)
            self.assertFalse(output.exists())

if __name__=="__main__":
    unittest.main()
