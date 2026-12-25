"""A service acting for a person: the orders and meetings endpoints against the endpoint test kit,
and against the sidecar with the integration kit, which is the person, the acting service and the
people who answer a leave."""

from __future__ import annotations

import pytest

from ankka import Acting, Ankka, Principal, ScriptedLeaves, ScriptedServices
from ankka.testkit import EndpointTestKit
from ankka.testkit.integration import AnkkaTestKit

from examples.shopping_cart.acting import MeetingsEndpoint, OrdersEndpoint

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
