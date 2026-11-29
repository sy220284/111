#!/usr/bin/env python3
import unittest
from pathlib import Path

from check_protocol_schema_alignment import verify

ROOT = Path(__file__).resolve().parents[2]
UPSTREAM = ROOT / "upstream/codex/codex-rs/app-server-protocol"
ANDROID = ROOT / "android-app/app/src/main/java/io/github/sy220284/codexandroid"


class SchemaAlignmentTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.protocol = (UPSTREAM / "src/protocol/common.rs").read_text(encoding="utf-8")
        cls.schemas = UPSTREAM / "schema/json/v2"
        cls.thread = (UPSTREAM / "src/protocol/v2/thread.rs").read_text(encoding="utf-8")
        cls.project = (ANDROID / "ProjectRequestContract.kt").read_text(encoding="utf-8")
        cls.turn = (UPSTREAM / "src/protocol/v2/turn.rs").read_text(encoding="utf-8")
        cls.turn_contract = (ANDROID / "TurnRequestContract.kt").read_text(encoding="utf-8")
        cls.connection = (ANDROID / "CodexConnection.kt").read_text(encoding="utf-8")

    def test_stable_dtos_and_experimental_project_field(self):
        errors, stats = verify(self.protocol, self.schemas, self.thread,
                               self.project, self.connection, self.turn, self.turn_contract)
        self.assertEqual([], errors)
        self.assertEqual(199, stats["methods"])
        self.assertEqual(206, stats["stableClientDtoSchemas"])
        for dto in ("ModelProviderModelVerifyParams", "ModelProviderModelVerifyResponse"):
            self.assertTrue((self.schemas / (dto + ".json")).is_file(), dto)
        self.assertEqual(8, stats["hostRequestMethods"])

    def test_missing_android_project_binding_is_detected(self):
        errors, _ = verify(self.protocol, self.schemas, self.thread,
                           self.project.replace('put("projectId", projectId)', ''),
                           self.connection, self.turn, self.turn_contract)
        self.assertTrue(any("未携带 projectId" in e for e in errors))

    def test_dynamic_tool_host_registration_is_verified(self):
        errors, stats = verify(self.protocol, self.schemas, self.thread,
                               self.project, self.connection, self.turn, self.turn_contract)
        self.assertEqual([], errors)
        self.assertTrue(stats["dynamicToolsHostRegistered"])

    def test_missing_dynamic_tool_registration_is_detected(self):
        broken = self.project.replace(
            'put("dynamicTools", AndroidDynamicToolContract.specs())', '')
        errors, _ = verify(self.protocol, self.schemas, self.thread,
                           broken, self.connection, self.turn, self.turn_contract)
        self.assertTrue(any("未注册官方 DynamicToolSpec" in error for error in errors))

    def test_missing_dynamic_tool_experimental_field_is_detected(self):
        broken = self.thread.replace(
            '#[experimental("thread/start.dynamicTools")]', '')
        errors, _ = verify(self.protocol, self.schemas, broken,
                           self.project, self.connection, self.turn, self.turn_contract)
        self.assertTrue(any("缺少实验性 dynamicTools" in error for error in errors))

    def test_plan_mode_experimental_binding_is_verified(self):
        errors, _ = verify(self.protocol, self.schemas, self.thread,
                           self.project, self.connection, self.turn,
                           self.turn_contract.replace('args.put("collaborationMode",', 'args.put("renamed",'))
        self.assertTrue(any("缺少 collaborationMode" in e for e in errors))

    def test_initialization_handshake_order_is_enforced(self):
        broken = self.connection.replace('write(epoch, JSONObject().put("method", "initialized")', 'write(epoch, JSONObject().put("method", "removed")')
        errors, _ = verify(self.protocol, self.schemas, self.thread,
                           self.project, broken, self.turn, self.turn_contract)
        self.assertTrue(any("initialize" in e and "initialized" in e for e in errors))

    def test_business_requests_cannot_open_before_handshake(self):
        broken = self.connection.replace('ownership.markReady(epoch)', 'ownership.owns(epoch)')
        errors, _ = verify(self.protocol, self.schemas, self.thread,
                           self.project, broken, self.turn, self.turn_contract)
        self.assertTrue(any("才开放普通请求" in e for e in errors))

    def test_missing_experimental_capability_is_detected(self):
        errors, _ = verify(self.protocol, self.schemas, self.thread,
                           self.project,
                           self.connection.replace('.put("experimentalApi", true)', ''),
                           self.turn, self.turn_contract)
        self.assertTrue(any("未声明实验协议能力" in e for e in errors))


if __name__ == "__main__":
    unittest.main()
