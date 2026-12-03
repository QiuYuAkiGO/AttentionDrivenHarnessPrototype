# 场景：验证过去时段日常承诺（周明借用备用投影仪，2026-10-10 09:00 至 2026-10-12 18:00）
# 在有效期前、开始时刻、有效期内、排他右边界与实时旧调用下的召回、L0/L1 目录、L2 审计及跨会话隔离。

from acceptance import ROOT, ServicePair, context, event, query, ref, stop

SCOPE = "console:replay-projector"
OTHER_SCOPE = "console:other-audience"
TOPIC = "备用投影仪借用"
CONTENT = "周明借用备用投影仪，10月10日上午9点起生效，至10月12日下午6点归还。"
BEFORE = "2026-10-10T08:59:59+08:00"
EFFECTIVE = "2026-10-10T09:00:00+08:00"
INSIDE = "2026-10-11T12:00:00+08:00"
VALID_UNTIL = "2026-10-12T18:00:00+08:00"


def scoped(route, scope=SCOPE, **fields):
    role = "ORCHESTRATOR" if route == "organize" else "MASTER"
    return dict(context=context(scope, role), **fields)


def test_temporal_commitment_replay():
    pair = ServicePair(ROOT.parent / "neuralcloud-harness")
    try:
        pair.memory()
        assertion = dict(
            subject_id=TOPIC,
            predicate="commitment",
            value="周明归还备用投影仪",
            effective_at=EFFECTIVE,
            valid_until=VALID_UNTIL,
        )
        rc = pair.api(
            "ingest",
            event(
                "replay-projector-1",
                CONTENT,
                scope=SCOPE,
                speaker="周明",
                topic=TOPIC,
                occurred_at=EFFECTIVE,
                assertion=assertion,
            ),
        )
        src = ref(rc)
        while True:
            page = pair.api("organize", scoped("organize", limit=32))
            if page["organized_seq"] == page["read_seq"]:
                break

        # 依次验证：有效期前、开始时刻、有效期内、排他右边界（valid_until）、不带 as_of_valid 的实时旧调用
        windows = [
            ("有效期前", BEFORE, False),
            ("开始时刻", EFFECTIVE, True),
            ("有效期内", INSIDE, True),
            ("排他边界", VALID_UNTIL, False),
            ("实时旧调用", None, False),
        ]
        for label, at, active in windows:
            extra = {"as_of_valid": at} if at is not None else {}
            recalled = pair.api("recall", query("备用投影仪", scope=SCOPE, **extra))["items"]
            l0 = pair.api("cards", scoped("cards", view="L0", limit=32, **extra))["items"]
            l1 = pair.api("cards", scoped("cards", view="L1", axis="SUBJECT", title=TOPIC, limit=12, **extra))["items"]
            l2 = pair.api("read", scoped("read", targets=[src], use="CITE", **extra))["items"][0]
            assert any(i["ref"] == src for i in recalled) is active, label
            assert any(c["ref"] == src and c["priority"] == "OPEN" for c in l0) is active, label
            assert any(i["ref"] == src for c in l1 for i in c.get("items", [])) is active, label
            assert l2["status"] == "ONLINE" and l2["ref"] == src and l2["text"] == CONTENT, label
            assert l2["assertion_active"] is active, label

        # 跨 audience 隔离：其他会话在有效期内不可读到 L2，且 L0 目录不暴露该承诺
        unauth = pair.api("read", scoped("read", scope=OTHER_SCOPE, targets=[src], use="CITE", as_of_valid=INSIDE))["items"][0]
        assert unauth["status"] == "NOT_FOUND"
        other_l0 = pair.api("cards", scoped("cards", scope=OTHER_SCOPE, view="L0", limit=32, as_of_valid=INSIDE))["items"]
        assert all(c["ref"] != src for c in other_l0)
    finally:
        stop(pair.mproc)


if __name__ == "__main__":
    test_temporal_commitment_replay()
