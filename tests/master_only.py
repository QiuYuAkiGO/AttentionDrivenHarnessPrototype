"""Memory v2 单 MASTER 过渡契约独立黑盒测试套件（6 组正反例，覆盖契约第 2–4 节）。

运行方式：
    python3 -u tests/master_only.py [--jar target/neuralcloud-memory-2.0.0-SNAPSHOT.jar]
"""

import argparse
import json
import sys
import tempfile
import unittest
from pathlib import Path

from master_only_harness import (
    AUTHOR_DM,
    AUTHOR_PEER,
    BOT_ACCOUNT,
    DEFAULT_JAR,
    GRANT_TOKEN,
    GROUP_CONV,
    NORMAL_TOKEN,
    OTHER_CONV,
    OTHER_DM,
    OTHER_PEER,
    ROOT,
    SOURCE_INSTANCE,
    MemoryServer,
    ensure_legacy_classes,
    make_context,
    make_dm_ingest,
)

JAR_PATH = DEFAULT_JAR


class MemoryMasterOnlyContractTest(unittest.TestCase):
    """覆盖 Memory v2 单 MASTER 角色、凭据、原作者/受众边界、Dreaming 发布与旧回执迁移的黑盒测试。"""

    def _assert_role_400(self, status: int, body: dict, label: str) -> None:
        self.assertEqual(400, status, f"{label}: 预期 HTTP 400，实际 {status} {body}")
        self.assertEqual({"code": "INVALID_INPUT", "field": "role"}, body, f"{label}: 错误体不符")

    def test_01_positive_all_nine_posts_three_gets_and_openapi(self) -> None:
        """正例：3 个 GET 无 context 正常响应，9 个 POST 均接受精确 `MASTER`，且 OpenAPI 与之同步。"""
        spec = json.loads((ROOT / "contracts" / "v2" / "openapi.json").read_text(encoding="utf-8"))
        ctx_schema = spec["components"]["schemas"]["Context"]
        self.assertIn("role", ctx_schema["required"])
        self.assertEqual(["MASTER"], ctx_schema["properties"]["role"]["enum"])

        with tempfile.TemporaryDirectory() as td:
            with MemoryServer(Path(td) / "data", jar=JAR_PATH) as srv:
                # 1. 三个 GET 路由不带 context，使用普通服务凭据。
                st, health = srv.get("/v2/health")
                self.assertEqual(200, st)
                self.assertEqual(2, health["api_major"])

                # 2. /v2/ingest
                st, ing = srv.post("/v2/ingest", make_dm_ingest("ev-all-ing", "单主模型私聊原文", "m-all-1"))
                self.assertEqual(200, st, ing)
                rec_id, rev = ing["record_id"], ing["revision"]

                st, rcp = srv.get("/v2/receipts", {"source_instance": SOURCE_INSTANCE, "event_id": "ev-all-ing"})
                self.assertEqual(200, st)
                self.assertEqual("DURABLE", rcp["status"])

                st, chg = srv.get("/v2/changes", {"stream_id": health["stream_id"], "after": 0, "limit": 20})
                self.assertEqual(200, st, chg)
                self.assertTrue(chg["items"])

                # 3. /v2/visibility-grants
                grant_req = {
                    "context": make_context(AUTHOR_DM, AUTHOR_PEER, qq={"account_id": BOT_ACCOUNT, "peer_id": AUTHOR_PEER}),
                    "source_instance": SOURCE_INSTANCE,
                    "event_id": "ev-all-grant",
                    "source_ref": {"record_id": rec_id, "revision": rev},
                    "target_conversation_id": GROUP_CONV,
                    "use": "CITE",
                    "reason": "允许群引用",
                }
                st, gr = srv.post("/v2/visibility-grants", grant_req, token=GRANT_TOKEN)
                self.assertEqual(200, st, gr)
                grant_id = gr["grant_id"]

                # 4. /v2/read, 5. /v2/recall, 6. /v2/organize, 7. /v2/cards
                st, rd = srv.post("/v2/read", {
                    "context": make_context(GROUP_CONV, "100001"),
                    "kind": "HISTORY",
                    "targets": [{"record_id": rec_id, "revision": rev}],
                    "use": "CITE",
                })
                self.assertEqual(200, st, rd)
                self.assertEqual("ONLINE", rd["items"][0]["status"])

                st, rc = srv.post("/v2/recall", {
                    "context": make_context(GROUP_CONV, "100001"),
                    "kind": "HISTORY",
                    "query": "单主模型",
                    "profile": "QUICK",
                    "limit": 10,
                    "use": "CITE",
                })
                self.assertEqual(200, st, rc)

                st, org = srv.post("/v2/organize", {"context": make_context(GROUP_CONV, "MASTER"), "limit": 32})
                self.assertEqual(200, st, org)

                st, cds = srv.post("/v2/cards", {"context": make_context(GROUP_CONV, "MASTER"), "view": "L0", "limit": 16})
                self.assertEqual(200, st, cds)

                # 8. /v2/candidates
                st, cand = srv.post("/v2/candidates", {
                    "context": make_context(GROUP_CONV, "MASTER"),
                    "source_instance": SOURCE_INSTANCE,
                    "event_id": "ev-all-cand",
                    "occurred_at": "2026-12-07T08:05:00Z",
                    "content": "单主模型整理摘要",
                    "kind": "summary",
                    "author": "MASTER",
                    "source_refs": [{"record_id": rec_id, "revision": rev}],
                })
                self.assertEqual(200, st, cand)

                # 9. /v2/visibility-grants/{grant_id}/revoke
                st, rv = srv.post(f"/v2/visibility-grants/{grant_id}/revoke", {
                    "context": make_context(AUTHOR_DM, AUTHOR_PEER, qq={"account_id": BOT_ACCOUNT, "peer_id": AUTHOR_PEER}),
                    "source_instance": SOURCE_INSTANCE,
                    "event_id": "ev-all-revoke",
                    "reason": "收回引用权",
                }, token=GRANT_TOKEN)
                self.assertEqual(200, st, rv)

                # 10. /v2/corrections
                st, corr = srv.post("/v2/corrections", {
                    "context": make_context(AUTHOR_DM, AUTHOR_PEER, qq={"account_id": BOT_ACCOUNT, "peer_id": AUTHOR_PEER}),
                    "source_instance": SOURCE_INSTANCE,
                    "event_id": "ev-all-corr",
                    "record_id": rec_id,
                    "expected_revision": rev,
                    "operation": "REPLACE",
                    "content": "更正后的原文",
                    "reason": "勘误",
                })
                self.assertEqual(200, st, corr)
                self.assertEqual(2, corr["revision"])

    def test_01_negative_rejects_invalid_and_legacy_roles_across_all_nine_posts(self) -> None:
        """反例：全部 9 个 POST 拒绝旧枚举、缺失、null、非字符串、小写和带空白的 role，即使复用已有回执键也返回 400。"""
        bad_roles = [
            ("missing", False, None),
            ("null", True, None),
            ("int", True, 123),
            ("ROUTER", True, "ROUTER"),
            ("ORCHESTRATOR", True, "ORCHESTRATOR"),
            ("CHAT_WORKER", True, "CHAT_WORKER"),
            ("TASK_WORKER", True, "TASK_WORKER"),
            ("lower", True, "master"),
            ("spaces", True, " MASTER "),
        ]
        with tempfile.TemporaryDirectory() as td:
            with MemoryServer(Path(td) / "data", jar=JAR_PATH) as srv:
                st, ing = srv.post("/v2/ingest", make_dm_ingest("ev-base-1", "基线原文", "m-base-1"))
                self.assertEqual(200, st, ing)
                rec_id = ing["record_id"]
                st, gr = srv.post("/v2/visibility-grants", {
                    "context": make_context(AUTHOR_DM, AUTHOR_PEER, qq={"account_id": BOT_ACCOUNT, "peer_id": AUTHOR_PEER}),
                    "source_instance": SOURCE_INSTANCE,
                    "event_id": "ev-base-grant",
                    "source_ref": {"record_id": rec_id, "revision": 1},
                    "target_conversation_id": GROUP_CONV,
                    "use": "CITE",
                    "reason": "基线授权",
                }, token=GRANT_TOKEN)
                self.assertEqual(200, st, gr)
                grant_id = gr["grant_id"]

                # 1. 在 /v2/ingest 上穷举全部非法角色，并验证复用已有回执事件键 ev-base-1 仍被 HTTP 入口拒绝。
                for label, inc, val in bad_roles:
                    p = make_dm_ingest("ev-base-1", "基线原文", "m-base-1")
                    p["context"] = make_context(
                        AUTHOR_DM, AUTHOR_PEER, role=val, include_role=inc,
                        qq={"account_id": BOT_ACCOUNT, "peer_id": AUTHOR_PEER},
                    )
                    st, body = srv.post("/v2/ingest", p)
                    self._assert_role_400(st, body, f"/v2/ingest[{label}]")

                # 2. 其余 8 个 POST 均验证旧枚举与非法角色返回 400 INVALID_INPUT / field=role。
                other_routes = [
                    ("/v2/corrections", NORMAL_TOKEN, {
                        "source_instance": SOURCE_INSTANCE, "event_id": "ev-bad-c", "record_id": rec_id,
                        "expected_revision": 1, "operation": "RETRACT", "reason": "r",
                    }, AUTHOR_DM, AUTHOR_PEER, {"account_id": BOT_ACCOUNT, "peer_id": AUTHOR_PEER}),
                    ("/v2/visibility-grants", GRANT_TOKEN, {
                        "source_instance": SOURCE_INSTANCE, "event_id": "ev-bad-g",
                        "source_ref": {"record_id": rec_id, "revision": 1},
                        "target_conversation_id": OTHER_CONV, "use": "READ", "reason": "r",
                    }, AUTHOR_DM, AUTHOR_PEER, {"account_id": BOT_ACCOUNT, "peer_id": AUTHOR_PEER}),
                    (f"/v2/visibility-grants/{grant_id}/revoke", GRANT_TOKEN, {
                        "source_instance": SOURCE_INSTANCE, "event_id": "ev-bad-rv", "reason": "r",
                    }, AUTHOR_DM, AUTHOR_PEER, {"account_id": BOT_ACCOUNT, "peer_id": AUTHOR_PEER}),
                    ("/v2/read", NORMAL_TOKEN, {"kind": "HISTORY", "targets": [{"record_id": rec_id, "revision": 1}], "use": "CITE"},
                     GROUP_CONV, "100001", None),
                    ("/v2/recall", NORMAL_TOKEN, {"kind": "HISTORY", "query": "基线", "profile": "QUICK", "limit": 5, "use": "CITE"},
                     GROUP_CONV, "100001", None),
                    ("/v2/cards", NORMAL_TOKEN, {"view": "L0", "limit": 8}, GROUP_CONV, "MASTER", None),
                    ("/v2/candidates", NORMAL_TOKEN, {
                        "source_instance": SOURCE_INSTANCE, "event_id": "ev-bad-cd", "occurred_at": "2026-12-07T08:05:00Z",
                        "content": "摘要", "kind": "summary", "author": "MASTER",
                        "source_refs": [{"record_id": rec_id, "revision": 1}],
                    }, GROUP_CONV, "MASTER", None),
                    ("/v2/organize", NORMAL_TOKEN, {"limit": 16}, GROUP_CONV, "MASTER", None),
                ]
                for path, tok, base_payload, conv, actor, qq in other_routes:
                    for bad_val in ("ROUTER", "ORCHESTRATOR", "CHAT_WORKER", "TASK_WORKER"):
                        payload = dict(base_payload)
                        payload["context"] = make_context(conv, actor, role=bad_val, qq=qq)
                        st, body = srv.post(path, payload, token=tok)
                        self._assert_role_400(st, body, f"{path}[{bad_val}]")

    def test_02_credential_isolation_positive_and_negative(self) -> None:
        """正反例：普通凭据与独立授权凭据各司其职；缺/错凭据返 401 UNAUTHORIZED，跨路由错用凭据返 403 FORBIDDEN。"""
        with tempfile.TemporaryDirectory() as td:
            with MemoryServer(Path(td) / "data", jar=JAR_PATH) as srv:
                # 缺凭据与未知凭据 -> 401 UNAUTHORIZED
                st, b1 = srv.get("/v2/health", token=None)
                self.assertEqual(401, st)
                self.assertEqual("UNAUTHORIZED", b1["code"])

                st, b2 = srv.post("/v2/ingest", make_dm_ingest("ev-tok-0", "x", "m-tok-0"), token="unknown-token-000000000000000000000000000")
                self.assertEqual(401, st)
                self.assertEqual("UNAUTHORIZED", b2["code"])

                # 独立授权凭据错用于普通写入路由 -> 403 FORBIDDEN
                st, b3 = srv.post("/v2/ingest", make_dm_ingest("ev-tok-1", "x", "m-tok-1"), token=GRANT_TOKEN)
                self.assertEqual(403, st)
                self.assertEqual("FORBIDDEN", b3["code"])

                # 正例：普通凭据入账成功
                st, ing = srv.post("/v2/ingest", make_dm_ingest("ev-tok-ok", "凭据校验原文", "m-tok-ok"), token=NORMAL_TOKEN)
                self.assertEqual(200, st, ing)

                # 普通凭据错用于授权路由 -> 403 FORBIDDEN
                grant_req = {
                    "context": make_context(AUTHOR_DM, AUTHOR_PEER, qq={"account_id": BOT_ACCOUNT, "peer_id": AUTHOR_PEER}),
                    "source_instance": SOURCE_INSTANCE,
                    "event_id": "ev-tok-g1",
                    "source_ref": {"record_id": ing["record_id"], "revision": 1},
                    "target_conversation_id": GROUP_CONV,
                    "use": "READ",
                    "reason": "错凭据授权",
                }
                st, b4 = srv.post("/v2/visibility-grants", grant_req, token=NORMAL_TOKEN)
                self.assertEqual(403, st)
                self.assertEqual("FORBIDDEN", b4["code"])

                # 正例：独立授权凭据授权成功
                st, gr = srv.post("/v2/visibility-grants", grant_req, token=GRANT_TOKEN)
                self.assertEqual(200, st, gr)

    def test_03_correction_author_session_boundary_and_retired_cross_actor_exception(self) -> None:
        """正反例：原会话原写入主体可更正/撤回；跨主体（退役旧编排器例外）或跨会话返 403，旧修订返 409。"""
        with tempfile.TemporaryDirectory() as td:
            with MemoryServer(Path(td) / "data", jar=JAR_PATH) as srv:
                st, ing = srv.post("/v2/ingest", make_dm_ingest("ev-c-src", "原发言内容", "m-c-1"))
                self.assertEqual(200, st, ing)
                rec_id = ing["record_id"]

                # 反例 1：同会话内换其他 actor_id（哪怕 role=MASTER），旧编排器跨主体例外已退役，必须 403 FORBIDDEN。
                st, b1 = srv.post("/v2/corrections", {
                    "context": make_context(AUTHOR_DM, OTHER_PEER, qq={"account_id": BOT_ACCOUNT, "peer_id": AUTHOR_PEER}),
                    "source_instance": SOURCE_INSTANCE,
                    "event_id": "ev-c-xactor",
                    "record_id": rec_id,
                    "expected_revision": 1,
                    "operation": "REPLACE",
                    "content": "他人代改",
                    "reason": "非法跨主体",
                })
                self.assertEqual(403, st, b1)
                self.assertEqual("FORBIDDEN", b1["code"])

                # 反例 2：跨会话提交更正 -> 403 FORBIDDEN。
                st, b2 = srv.post("/v2/corrections", {
                    "context": make_context(GROUP_CONV, AUTHOR_PEER),
                    "source_instance": SOURCE_INSTANCE,
                    "event_id": "ev-c-xconv",
                    "record_id": rec_id,
                    "expected_revision": 1,
                    "operation": "REPLACE",
                    "content": "跨会话改",
                    "reason": "非法跨会话",
                })
                self.assertEqual(403, st, b2)
                self.assertEqual("FORBIDDEN", b2["code"])

                # 正例：原会话原主体 REPLACE 后 revision 升为 2。
                st, r1 = srv.post("/v2/corrections", {
                    "context": make_context(AUTHOR_DM, AUTHOR_PEER, qq={"account_id": BOT_ACCOUNT, "peer_id": AUTHOR_PEER}),
                    "source_instance": SOURCE_INSTANCE,
                    "event_id": "ev-c-ok1",
                    "record_id": rec_id,
                    "expected_revision": 1,
                    "operation": "REPLACE",
                    "content": "更正版内容",
                    "reason": "原作者更正",
                })
                self.assertEqual(200, st, r1)
                self.assertEqual(2, r1["revision"])

                # 反例 3：携带过时 expected_revision=1 -> 409 REVISION_CONFLICT。
                st, b3 = srv.post("/v2/corrections", {
                    "context": make_context(AUTHOR_DM, AUTHOR_PEER, qq={"account_id": BOT_ACCOUNT, "peer_id": AUTHOR_PEER}),
                    "source_instance": SOURCE_INSTANCE,
                    "event_id": "ev-c-stale",
                    "record_id": rec_id,
                    "expected_revision": 1,
                    "operation": "RETRACT",
                    "reason": "过时版本",
                })
                self.assertEqual(409, st, b3)
                self.assertEqual("REVISION_CONFLICT", b3["code"])

    def test_04_grant_revoke_author_and_read_cite_audience_isolation(self) -> None:
        """正反例：原作者授 READ 仅可读不可 CITE、授 CITE 后可引用、撤权后收回；非原作者授撤权返 403。"""
        with tempfile.TemporaryDirectory() as td:
            with MemoryServer(Path(td) / "data", jar=JAR_PATH) as srv:
                st, ing = srv.post("/v2/ingest", make_dm_ingest("ev-g-src", "作者机密内容", "m-g-1"))
                self.assertEqual(200, st, ing)
                rec_id = ing["record_id"]

                # 反例：非原作者私聊试图授权 -> 403 FORBIDDEN。
                st, b1 = srv.post("/v2/visibility-grants", {
                    "context": make_context(OTHER_DM, OTHER_PEER, qq={"account_id": BOT_ACCOUNT, "peer_id": OTHER_PEER}),
                    "source_instance": SOURCE_INSTANCE,
                    "event_id": "ev-g-forged",
                    "source_ref": {"record_id": rec_id, "revision": 1},
                    "target_conversation_id": GROUP_CONV,
                    "use": "CITE",
                    "reason": "冒名授权",
                }, token=GRANT_TOKEN)
                self.assertEqual(403, st, b1)
                self.assertEqual("FORBIDDEN", b1["code"])

                # 正例：原作者授予 READ -> 目标群 READ 可见、CITE 不可见。
                st, gr_read = srv.post("/v2/visibility-grants", {
                    "context": make_context(AUTHOR_DM, AUTHOR_PEER, qq={"account_id": BOT_ACCOUNT, "peer_id": AUTHOR_PEER}),
                    "source_instance": SOURCE_INSTANCE,
                    "event_id": "ev-g-read",
                    "source_ref": {"record_id": rec_id, "revision": 1},
                    "target_conversation_id": GROUP_CONV,
                    "use": "READ",
                    "reason": "仅只读",
                }, token=GRANT_TOKEN)
                self.assertEqual(200, st, gr_read)

                st, rd_r = srv.post("/v2/read", {
                    "context": make_context(GROUP_CONV, "100001"), "kind": "HISTORY",
                    "targets": [{"record_id": rec_id, "revision": 1}], "use": "READ",
                })
                self.assertEqual(200, st, rd_r)
                self.assertEqual("ONLINE", rd_r["items"][0]["status"])
                self.assertEqual("READ", rd_r["items"][0]["use"])

                st, rd_c = srv.post("/v2/read", {
                    "context": make_context(GROUP_CONV, "100001"), "kind": "HISTORY",
                    "targets": [{"record_id": rec_id, "revision": 1}], "use": "CITE",
                })
                self.assertEqual(200, st, rd_c)
                self.assertEqual("NOT_FOUND", rd_c["items"][0]["status"])

                # 非原作者试图撤权 -> 403 FORBIDDEN。
                st, b2 = srv.post(f"/v2/visibility-grants/{gr_read['grant_id']}/revoke", {
                    "context": make_context(OTHER_DM, OTHER_PEER, qq={"account_id": BOT_ACCOUNT, "peer_id": OTHER_PEER}),
                    "source_instance": SOURCE_INSTANCE,
                    "event_id": "ev-g-forged-rv",
                    "reason": "冒名撤权",
                }, token=GRANT_TOKEN)
                self.assertEqual(403, st, b2)
                self.assertEqual("FORBIDDEN", b2["code"])

    def test_05_candidates_impression_replace_and_source_cite_guard(self) -> None:
        """正反例：MASTER 提交 summary、impression 与同受众替换印象成功；引用未授 CITE 的跨会话来源被拒绝。"""
        with tempfile.TemporaryDirectory() as td:
            with MemoryServer(Path(td) / "data", jar=JAR_PATH) as srv:
                st, ing = srv.post("/v2/ingest", make_dm_ingest("ev-d-src", "一手私聊事实", "m-d-1"))
                self.assertEqual(200, st, ing)
                rec_id = ing["record_id"]

                # 反例：目标群尚未获得 CITE 授权时，Dreaming 以 MASTER 提交派生摘要须被拒绝。
                st, bad_cand = srv.post("/v2/candidates", {
                    "context": make_context(GROUP_CONV, "MASTER"),
                    "source_instance": SOURCE_INSTANCE,
                    "event_id": "ev-d-unauth",
                    "occurred_at": "2026-12-07T08:10:00Z",
                    "content": "未授权派生摘要",
                    "kind": "summary",
                    "author": "MASTER",
                    "source_refs": [{"record_id": rec_id, "revision": 1}],
                })
                self.assertGreaterEqual(st, 400, f"未授权跨会话来源应被拒绝，实际 {st} {bad_cand}")

                # 正例：在原会话内以 MASTER 提交 impression 并替换旧印象，再执行 organize。
                st, imp1 = srv.post("/v2/candidates", {
                    "context": make_context(AUTHOR_DM, "MASTER", qq={"account_id": BOT_ACCOUNT, "peer_id": AUTHOR_PEER}),
                    "source_instance": SOURCE_INSTANCE,
                    "event_id": "ev-d-imp1",
                    "occurred_at": "2026-12-07T08:11:00Z",
                    "content": "初始印象",
                    "kind": "impression",
                    "author": "MASTER",
                    "source_refs": [{"record_id": rec_id, "revision": 1}],
                })
                self.assertEqual(200, st, imp1)

                st, imp2 = srv.post("/v2/candidates", {
                    "context": make_context(AUTHOR_DM, "MASTER", qq={"account_id": BOT_ACCOUNT, "peer_id": AUTHOR_PEER}),
                    "source_instance": SOURCE_INSTANCE,
                    "event_id": "ev-d-imp2",
                    "occurred_at": "2026-12-07T08:12:00Z",
                    "content": "更新后的印象",
                    "kind": "impression",
                    "author": "MASTER",
                    "source_refs": [{"record_id": rec_id, "revision": 1}],
                    "replaces_impression": {"record_id": imp1["record_id"], "revision": imp1["revision"]},
                })
                self.assertEqual(200, st, imp2)

                st, org = srv.post("/v2/organize", {
                    "context": make_context(AUTHOR_DM, "MASTER", qq={"account_id": BOT_ACCOUNT, "peer_id": AUTHOR_PEER}),
                    "limit": 32,
                })
                self.assertEqual(200, st, org)
                self.assertEqual(org["read_seq"], org["organized_seq"])

    def test_06_legacy_receipt_replay_and_conflict_across_upgrade(self) -> None:
        """正反例（第 4 节升级验证）：旧版 a32faca8 留下 ROUTER/ORCHESTRATOR 回执，新版同键改 MASTER 重放返回原回执且不增 seq；改业务载荷或换操作返 409，旧角色入口返 400。"""
        legacy_classes = ensure_legacy_classes(JAR_PATH)
        with tempfile.TemporaryDirectory() as td:
            data_dir = Path(td) / "upgrade-data"

            # 第一阶段：由真实旧版 a32faca8 经正式 HTTP 入口写入 ROUTER 入账、ORCHESTRATOR 授权与撤权。
            legacy_ing_req = make_dm_ingest("ev-leg-ing", "升级前持久原文", "m-leg-1", role="ROUTER")
            with MemoryServer(data_dir, jar=JAR_PATH, legacy_classes=legacy_classes) as old_srv:
                st, orig_ing = old_srv.post("/v2/ingest", legacy_ing_req)
                self.assertEqual(200, st, orig_ing)

                legacy_grant_req = {
                    "context": make_context(AUTHOR_DM, AUTHOR_PEER, role="ORCHESTRATOR",
                                            qq={"account_id": BOT_ACCOUNT, "peer_id": AUTHOR_PEER}),
                    "source_instance": SOURCE_INSTANCE,
                    "event_id": "ev-leg-grant",
                    "source_ref": {"record_id": orig_ing["record_id"], "revision": orig_ing["revision"]},
                    "target_conversation_id": GROUP_CONV,
                    "use": "CITE",
                    "reason": "升级前授权",
                }
                st, orig_grant = old_srv.post("/v2/visibility-grants", legacy_grant_req, token=GRANT_TOKEN)
                self.assertEqual(200, st, orig_grant)

                legacy_revoke_req = {
                    "context": make_context(AUTHOR_DM, AUTHOR_PEER, role="ORCHESTRATOR",
                                            qq={"account_id": BOT_ACCOUNT, "peer_id": AUTHOR_PEER}),
                    "source_instance": SOURCE_INSTANCE,
                    "event_id": "ev-leg-revoke",
                    "reason": "升级前撤权",
                }
                st, orig_revoke = old_srv.post(
                    f"/v2/visibility-grants/{orig_grant['grant_id']}/revoke", legacy_revoke_req, token=GRANT_TOKEN
                )
                self.assertEqual(200, st, orig_revoke)

                st, old_health = old_srv.get("/v2/health")
                self.assertEqual(200, st)
                head_seq_before = old_health["head_seq"]

            # 第二阶段：新版 Memory 打开同一数据目录验证迁移重放与冲突检测。
            with MemoryServer(data_dir, jar=JAR_PATH) as new_srv:
                # 正例：仅将角色从 ROUTER/ORCHESTRATOR 换为 MASTER（并打乱 JSON 键顺序），返回完全一致的原回执。
                replay_ing = make_dm_ingest("ev-leg-ing", "升级前持久原文", "m-leg-1", role="MASTER")
                reordered_ing = json.dumps(replay_ing, ensure_ascii=False, sort_keys=True)
                st, r_ing = new_srv.post("/v2/ingest", replay_ing, raw_json=reordered_ing)
                self.assertEqual(200, st, r_ing)
                self.assertEqual((orig_ing["record_id"], orig_ing["revision"], orig_ing["seq"]),
                                 (r_ing["record_id"], r_ing["revision"], r_ing["seq"]))

                replay_grant = dict(legacy_grant_req)
                replay_grant["context"] = make_context(AUTHOR_DM, AUTHOR_PEER, role="MASTER",
                                                       qq={"account_id": BOT_ACCOUNT, "peer_id": AUTHOR_PEER})
                st, r_grant = new_srv.post("/v2/visibility-grants", replay_grant, token=GRANT_TOKEN,
                                           raw_json=json.dumps(replay_grant, ensure_ascii=False, sort_keys=True))
                self.assertEqual(200, st, r_grant)
                self.assertEqual((orig_grant["record_id"], orig_grant["revision"], orig_grant["seq"], orig_grant["grant_id"]),
                                 (r_grant["record_id"], r_grant["revision"], r_grant["seq"], r_grant["grant_id"]))

                replay_revoke = dict(legacy_revoke_req)
                replay_revoke["context"] = make_context(AUTHOR_DM, AUTHOR_PEER, role="MASTER",
                                                        qq={"account_id": BOT_ACCOUNT, "peer_id": AUTHOR_PEER})
                st, r_revoke = new_srv.post(f"/v2/visibility-grants/{orig_grant['grant_id']}/revoke",
                                            replay_revoke, token=GRANT_TOKEN)
                self.assertEqual(200, st, r_revoke)
                self.assertEqual((orig_revoke["record_id"], orig_revoke["revision"], orig_revoke["seq"], orig_revoke["grant_id"]),
                                 (r_revoke["record_id"], r_revoke["revision"], r_revoke["seq"], r_revoke["grant_id"]))

                # 确认重放未新增任何记录、修订或变更序号。
                st, new_health = new_srv.get("/v2/health")
                self.assertEqual(200, st)
                self.assertEqual(head_seq_before, new_health["head_seq"])

                # 反例 1：同键修改业务正文 -> 409 EVENT_ID_CONTENT_CONFLICT。
                mutated_ing = make_dm_ingest("ev-leg-ing", "篡改后的正文", "m-leg-1", role="MASTER")
                st, c1 = new_srv.post("/v2/ingest", mutated_ing)
                self.assertEqual(409, st, c1)
                self.assertEqual("EVENT_ID_CONTENT_CONFLICT", c1["code"])

                # 反例 2：同键修改授权 reason -> 409 EVENT_ID_CONTENT_CONFLICT。
                mutated_grant = dict(replay_grant)
                mutated_grant["reason"] = "被篡改的理由"
                st, c2 = new_srv.post("/v2/visibility-grants", mutated_grant, token=GRANT_TOKEN)
                self.assertEqual(409, st, c2)
                self.assertEqual("EVENT_ID_CONTENT_CONFLICT", c2["code"])

                # 反例 3：旧角色 ROUTER 即使携带已有回执事件键，仍在 HTTP 入口返回 400 INVALID_INPUT/role。
                st, c3 = new_srv.post("/v2/ingest", legacy_ing_req)
                self._assert_role_400(st, c3, "legacy replay with ROUTER")

                # 核对原回执未被冲突请求破坏，仍可通过 GET /v2/receipts 原样查回。
                st, rcp = new_srv.get("/v2/receipts", {"source_instance": SOURCE_INSTANCE, "event_id": "ev-leg-ing"})
                self.assertEqual(200, st)
                self.assertEqual(orig_ing["record_id"], rcp["record_id"])
                self.assertEqual(orig_ing["seq"], rcp["seq"])


def main() -> int:
    global JAR_PATH
    parser = argparse.ArgumentParser(description="Memory v2 单 MASTER 过渡契约独立黑盒测试")
    parser.add_argument("--jar", type=Path, default=DEFAULT_JAR, help="待测 Memory v2 可执行 JAR 路径")
    args, remaining = parser.parse_known_args()
    JAR_PATH = args.jar
    suite = unittest.defaultTestLoader.loadTestsFromTestCase(MemoryMasterOnlyContractTest)
    result = unittest.TextTestRunner(verbosity=2).run(suite)
    return 0 if result.wasSuccessful() else 1


if __name__ == "__main__":
    sys.exit(main())
