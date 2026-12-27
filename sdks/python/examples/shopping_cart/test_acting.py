"""A service acting for a person: the orders and meetings endpoints against the endpoint test kit,
and against the sidecar with the integration kit, which is the person, the acting service and the
people who answer a leave."""

from __future__ import annotations

import asyncio
import json
import time

import pytest

from ankka import Acting, Ankka, Principal, ScriptedLeaves, ScriptedServices, ServiceRef
from ankka.client import ComponentClient
from ankka.testkit import EndpointTestKit
from ankka.testkit.integration import AnkkaTestKit, encode_principal

from examples.shopping_cart.acting import MeetingsEndpoint, OrdersEndpoint
from examples.shopping_cart.conformance import PrivateEndpoint

ADA = Principal("ada")


def test_a_route_reads_the_person_and_the_service_acting_for_them() -> None:
    kit = EndpointTestKit.of(OrdersEndpoint)
    smith = Principal("ada", acting=Acting("meetings", "smith", "leave-1", "meeting-42"))
    assert kit.get("/orders/", principal=ADA).text() == "orders of ada"
    assert kit.get("/orders/", principal=smith).text() == "orders of ada, read by meetings/smith for meeting-42"


def test_a_leave_is_asked_for_used_and_ended() -> None:
    services = ScriptedServices().answer("orders", lambda _: ScriptedServices.text("orders of ada"))
    leaves = ScriptedLeaves(services)
    kit = EndpointTestKit.of(MeetingsEndpoint)
    kit.endpoint.leaves = leaves

    code = kit.post("/meetings/meeting-42/leave", principal=ADA).text()
    assert [a.reference for a in leaves.asked] == ["meeting-42"]
    assert kit.get(f"/meetings/leaves/{code}", principal=ADA).text() == "not answered yet"
    leave = leaves.give(code, "ada")
    assert kit.get(f"/meetings/leaves/{code}", principal=ADA).text().startswith("ada gave it, until ")

    # Another person who learned the code reads nothing of hers, and ends nothing.
    bob = Principal("bob")
    assert kit.get(f"/meetings/orders/{code}", principal=bob).status == 403
    assert kit.post(f"/meetings/leaves/{code}/end", principal=bob).status == 403
    assert services.requests == []

    assert kit.get(f"/meetings/orders/{code}", principal=ADA).text() == "orders of ada"
    assert services.requests[0].headers == (("Authorization", f"Bearer token-{leave}"),)

    assert kit.post(f"/meetings/leaves/{code}/end", principal=ADA).text() == "ended"
    refused = kit.get(f"/meetings/orders/{code}", principal=ADA)
    assert (refused.status, refused.text()) == (409, "the leave was ended by the service")


def test_a_leave_that_allows_changes_is_asked_for_and_used_at_the_service_it_names() -> None:
    services = ScriptedServices().answer("orders", lambda _: ScriptedServices.text("placed"), project="shop")
    leaves = ScriptedLeaves(services)
    kit = EndpointTestKit.of(MeetingsEndpoint)
    kit.endpoint.leaves = leaves

    code = kit.post("/meetings/meeting-42/order-leave", principal=ADA).text()
    assert [(a.allows, a.services) for a in leaves.asked] == [("change", (("shop", "orders"),))]
    leave = leaves.give(code, "ada")
    assert kit.post(f"/meetings/orders/{code}", principal=Principal("bob")).status == 403
    assert services.requests == []

    assert kit.post(f"/meetings/orders/{code}", principal=ADA).text() == "placed"
    sent = services.requests[0]
    assert (sent.method, sent.path, sent.headers) == ("POST", "/orders/", (("Authorization", f"Bearer token-{leave}"),))
    counted = kit.get(f"/meetings/orders/{code}/changes", principal=ADA)
    assert counted.text() == "shop/orders: 0 answered, 0 refused"

    services.answer("orders", lambda _: ScriptedServices.text("no such card", status=404), project="shop")
    refused = kit.post(f"/meetings/orders/{code}", principal=ADA)
    assert (refused.status, refused.text()) == (404, "no such card")
    leaves.end_as_person(leave)
    assert kit.post(f"/meetings/orders/{code}", principal=ADA).status == 409


@pytest.mark.slow
async def test_the_test_kit_is_a_person_and_an_acting_service_in_every_language() -> None:
    service = Ankka.service().register(OrdersEndpoint).register(MeetingsEndpoint)
    async with await AnkkaTestKit.start(service) as kit:
        # docs:start acting-kit
        ada = kit.person_headers("ada")
        smith = kit.acting_headers("ada", "meetings", "smith", "meeting-42")
        orders = await kit.http.get("/orders/", headers=ada)
        assert orders.text == "orders of ada"
        orders = await kit.http.get("/orders/", headers=smith)
        assert orders.text == "orders of ada, read by meetings/smith for meeting-42"
        # The sidecar holds the leave to what it allows, as it would in a cluster.
        assert (await kit.http.post("/orders/", headers=smith)).status_code == 403

        # The service under test asks for a leave, and the test answers for the person.
        code = (await kit.http.post("/meetings/meeting-42/leave", headers=ada)).text
        asked = await kit.leaves.next()
        assert (asked.code, asked.reference) == (code, "meeting-42")
        leave = await kit.leaves.give(code, "ada")
        assert (await kit.http.get(f"/meetings/leaves/{code}", headers=ada)).text.startswith("ada gave")
        await kit.leaves.end(leave)
        refused = await kit.http.get(f"/meetings/orders/{code}", headers=ada)
        assert (refused.status_code, refused.text) == (409, "the leave was ended by the person")
        # docs:end acting-kit

        # Without a principal the route is refused, so the headers are what admitted it.
        assert (await kit.http.get("/orders/")).status_code == 401
        assert (await kit.http.post("/orders/", headers=ada)).text == "placed"
        assert (await kit.http.post("/orders/search", content="pens", headers=smith)).text == "orders matching pens"
        assert (await kit.http.get("/orders/payment-methods", headers=smith)).status_code == 403
        assert (await kit.http.get("/orders/payment-methods", headers=ada)).text == "visa"
        await kit.http.post("/meetings/meeting-43/leave", headers=ada)
        declined = await kit.leaves.next()
        await kit.leaves.decline(declined.code)
        assert (await kit.http.get(f"/meetings/leaves/{declined.code}", headers=ada)).text == "declined"


@pytest.mark.slow
async def test_a_leave_that_allows_changes_opens_a_marked_route_of_the_service_it_names() -> None:
    service = Ankka.service().register(OrdersEndpoint).register(MeetingsEndpoint)
    async with await AnkkaTestKit.start(service) as kit:
        # docs:start acting-change-test
        # `kit.service_ref` is the service under test, as a leave names it.
        named = kit.acting_headers("ada", "meetings", "smith", "meeting-42", changes_at=[kit.service_ref])
        assert (await kit.http.post("/orders/", headers=named)).text == "placed"

        # A leave that names another service opens nothing of this one.
        elsewhere = kit.acting_headers("ada", "meetings", "smith", "meeting-42", changes_at=[("shop", "ledger")])
        refused = await kit.http.post("/orders/", headers=elsewhere)
        assert refused.status_code == 403
        assert "the leave does not name this service" in refused.text
        # docs:end acting-change-test

        ada = kit.person_headers("ada")
        smith = kit.acting_headers("ada", "meetings", "smith", "meeting-42")

        async def refusal(method: str, path: str, headers: dict[str, str]) -> str:
            answer = await kit.http.request(method, path, headers=headers)
            assert answer.status_code == 403, answer.text
            return answer.text

        assert "the leave is read only" in await refusal("POST", "/orders/", smith)
        assert "not marked as changing for a person" in await refusal("POST", "/meetings/meeting-42/leave", named)
        assert "does not name this service" in await refusal("GET", "/orders/", elsewhere)
        assert (await kit.http.get("/orders/", headers=named)).text.startswith("orders of ada, read by")

        # The service asks for a leave that allows changes, and the test answers for the person.
        code = (await kit.http.post("/meetings/meeting-43/order-leave", headers=ada)).text
        asked = await kit.leaves.next()
        assert (asked.code, asked.allows, asked.services) == (code, "change", (("shop", "orders"),))
        assert (asked.project, asked.service) == kit.service_ref
        leave = await kit.leaves.give(code, "ada")
        counts = await kit.http.get(f"/meetings/orders/{code}/changes", headers=ada)
        assert counts.text == "shop/orders: 0 answered, 0 refused"
        await kit.leaves.end(leave)
        ended = await kit.http.post(f"/meetings/orders/{code}", headers=ada)
        assert (ended.status_code, ended.text) == (409, "the leave was ended by the person")

        await kit.http.post("/meetings/meeting-44/order-leave", headers=ada)
        declined = await kit.leaves.next()
        await kit.leaves.decline(declined.code)
        assert (await kit.http.get(f"/meetings/leaves/{declined.code}", headers=ada)).text == "declined"


@pytest.mark.slow
async def test_what_the_service_under_test_changed_under_a_leave_is_counted() -> None:
    async with await AnkkaTestKit.start(Ankka.service().register(PrivateEndpoint)) as kit:
        ada = kit.person_headers("ada")
        at = {"project": kit.service_ref.project, "service": kit.service_ref.name}
        asked = await kit.http.post("/private/leaves/changing", params=at, content="meeting-42", headers=ada)
        leave = await kit.leaves.give(asked.json()["code"], "ada")
        acting = Acting(*kit.service_ref, leave, "meeting-42", "change", [kit.service_ref])
        smith = {"X-Ankka-Local-Principal": f"{kit.caller_token} {encode_principal(Principal('ada', acting=acting))}"}
        assert (await kit.http.post("/private/changes", headers=smith)).text == "changed"
        expected = [{"service": str(kit.service_ref), "answered": 1, "refused": 0}]
        deadline = time.monotonic() + 40
        counts: object = None
        while counts != expected and time.monotonic() < deadline:
            await asyncio.sleep(0.5)
            counts = json.loads((await kit.http.get(f"/private/leaves/{leave}/changes", headers=ada)).text)
        assert counts == expected


def test_the_conformance_reference_answers_as_the_scala_one() -> None:
    leaves = ScriptedLeaves(ScriptedServices().answer("scripted", lambda _: ScriptedServices.text("done")))
    kit = EndpointTestKit.of(PrivateEndpoint, ComponentClient())
    kit.endpoint.leaves = leaves
    acting = Acting("meetings", "smith", "l1", "meeting-42", "change", [ServiceRef("local", "local")])
    told = json.loads(kit.get("/private/acting", principal=Principal("ada", acting=acting)).text())
    assert (told["acting"]["allowsChanges"], told["acting"]["services"]) == (True, ["local/local"])
    assert kit.post("/private/changes").text() == "changed"
    assert kit.post("/private/settings").text() == "set"

    asked = kit.post("/private/leaves/changing", body="m", query=[("project", "shop"), ("service", "scripted")])
    code = json.loads(asked.text())["code"]
    standing = json.loads(kit.get(f"/private/leaves/requests/{code}").text())
    assert (standing["state"], standing["allows"], standing["services"]) == ("open", None, [])
    leave = leaves.give(code, "ada")
    standing = json.loads(kit.get(f"/private/leaves/requests/{code}").text())
    assert (standing["allows"], standing["services"]) == ("change", ["shop/scripted"])
    changed = kit.post(f"/private/leaves/{leave}/change", query=[("service", "scripted"), ("path", "/changes")])
    assert changed.text() == "done"
    counts = json.loads(kit.get(f"/private/leaves/{leave}/changes").text())
    assert counts == [{"service": "shop/scripted", "answered": 0, "refused": 0}]
    read_only = leaves.give(json.loads(kit.post("/private/leaves", body="m").text())["code"], "ada")
    assert kit.get(f"/private/leaves/{read_only}/changes").status == 409
