"""Acting for a person (protocol 1.25, and 1.26 for a leave that allows changes): what the SDK declares, reads and sends. The rules a leave is
held to are the sidecar's, held by the conformance suite's ``http.*`` and ``leave.*`` cases."""

from __future__ import annotations

import asyncio
import base64
import json
from datetime import datetime, timedelta, timezone
from typing import Any

import grpc
import pytest

from ankka import (
    DONE,
    Acl,
    Acting,
    CommandContext,
    Done,
    Endpoint,
    ErrorCode,
    EventSourcedEntity,
    LeaveDeclined,
    LeaveGiven,
    LeaveLapsed,
    LeaveOpen,
    LeavePerson,
    LeaveReading,
    LeaveRefused,
    LeaveRequest,
    Leaves,
    LeavesUnavailable,
    McpEndpoint,
    Metadata,
    Principal,
    ScriptedLeaves,
    ScriptedServices,
    ServiceChanges,
    ServiceRef,
    Services,
    Socket,
    command,
    get,
    json_codec,
    post,
    socket,
)
from ankka._proto.ankka.protocol.v1 import client_pb2, endpoint_pb2, payload_pb2
from ankka.agent import Agent
from ankka.autonomous import AutonomousAgent
from ankka.client import CommandError
from ankka.consumer import Consumer
from ankka.effects.workflow import WorkflowEffect, WorkflowStepEffect
from ankka.graph import GraphConsumer
from ankka.key_value_entity import KeyValueEntity
from ankka.server import _principal, acting_refusal, changing_refusal
from ankka.service import Registry
from ankka.event_sourced_entity import RegistrationError
from ankka.testkit import EndpointTestKit, WorkflowTestKit
from ankka.testkit.integration import AnkkaTestKit, encode_principal
from ankka.timed_action import TimedAction
from ankka.view import View
from ankka.workflow import Workflow, step

TRACE = Metadata((("ankka-trace-id", "abc"), ("ankka-caller", "meetings#ask")))
BOUND = datetime(2027, 1, 1, tzinfo=timezone.utc)
BOUND_MILLIS = int(BOUND.timestamp() * 1000)


# ── Reading the acting service ───────────────────────────────────────────────


def test_a_principal_carries_the_acting_service_the_sidecar_sent() -> None:
    acting = endpoint_pb2.Acting(project="meetings", service="smith", leave="l1", reference="meeting-42", allows="read")
    read = _principal(endpoint_pb2.Principal(subject="ada", acting=acting))
    assert read.acting == Acting("meetings", "smith", "l1", "meeting-42", "read")
    assert read.acting is not None and read.acting.read_only
    assert _principal(endpoint_pb2.Principal(subject="ada")).acting is None


def test_a_principal_carries_what_a_leave_that_allows_changes_names() -> None:
    named = [payload_pb2.ServiceRef(project="shop", name="core")]
    acting = endpoint_pb2.Acting(project="meetings", service="smith", leave="l1", reference="m", allows="change", services=named)
    read = _principal(endpoint_pb2.Principal(subject="ada", acting=acting)).acting
    assert read == Acting("meetings", "smith", "l1", "m", "change", [ServiceRef("shop", "core")])
    assert read is not None and read.allows_changes and not read.read_only
    assert [str(s) for s in read.services] == ["shop/core"]
    assert not Acting("meetings", "smith", "l1", "m").allows_changes


class Rooms(Endpoint):
    prefix = "/rooms"
    acl = Acl.AUTHENTICATED

    @get("/who")
    def who(self) -> str:
        return self._who()

    @socket("/socket")
    async def open(self, socket: Socket) -> None:
        await socket.send(self._who())

    def _who(self) -> str:
        p = self.request.principal
        assert p is not None
        return f"{p.subject} by {p.acting.service if p.acting else 'nobody'}"


def test_the_endpoint_kit_states_an_acting_service_to_a_route_and_a_socket() -> None:
    kit = EndpointTestKit.of(Rooms)
    acting = Principal("ada", acting=Acting("meetings", "smith", "l1", "meeting-42"))
    assert kit.get("/rooms/who", principal=acting).text() == "ada by smith"
    assert kit.get("/rooms/who", principal=Principal("ada")).text() == "ada by nobody"
    assert kit.socket("/rooms/socket", principal=acting).sent == ["ada by smith"]


# ── The marks ────────────────────────────────────────────────────────────────


class Marked(Endpoint):
    prefix = "/marked"
    acl = Acl.AUTHENTICATED

    @get("/plain")
    def plain(self) -> str:
        return ""

    @post("/search", only_reads=True)
    def search(self) -> str:
        return ""

    @get("/mine", refuses_acting=True)
    def mine(self) -> str:
        return ""


class MarkedWhole(Endpoint):
    prefix = "/whole"
    acl = Acl.AUTHENTICATED
    only_reads = True
    refuses_acting = True

    @post("/plain")
    def plain(self) -> str:
        return ""

    @post("/writes", only_reads=False, refuses_acting=False)
    def writes(self) -> str:
        return ""


def _marks(message: Any) -> tuple[bool | None, bool | None]:
    return (
        message.only_reads if message.HasField("only_reads") else None,
        message.refuses_acting if message.HasField("refuses_acting") else None,
    )


def test_a_mark_is_sent_as_stated_and_left_out_when_unset() -> None:
    ep = Marked.to_endpoint()
    assert (ep.only_reads, ep.refuses_acting) == (False, False)
    assert {r.id: _marks(r) for r in ep.routes} == {"plain": (None, None), "search": (True, None), "mine": (None, True)}


def test_an_endpoints_marks_are_its_routes_unless_a_route_states_its_own() -> None:
    ep = MarkedWhole.to_endpoint()
    assert (ep.only_reads, ep.refuses_acting) == (True, True)
    assert {r.id: _marks(r) for r in ep.routes} == {"plain": (None, None), "writes": (False, False)}


@pytest.mark.parametrize("cls", [Marked, MarkedWhole])
def test_a_runtime_before_1_25_is_refused_a_service_that_declares_a_mark(cls: type[Endpoint]) -> None:
    registry = Registry()
    registry.endpoints[cls.endpoint_id()] = cls
    refusal = acting_refusal(registry, "1.24")
    assert refusal is not None and "protocol 1.24" in refusal and "need 1.25" in refusal and cls.__name__ in refusal
    assert acting_refusal(registry, "") is not None
    assert acting_refusal(registry, "1.25") is None


def test_a_runtime_before_1_25_is_declared_a_service_with_no_mark() -> None:
    registry = Registry()
    registry.endpoints[Rooms.endpoint_id()] = Rooms
    assert acting_refusal(registry, "1.24") is None


async def test_discovery_by_a_runtime_at_1_24_refuses_the_marks() -> None:
    from ankka import Ankka
    from ankka._proto.ankka.protocol.v1 import discovery_pb2, discovery_pb2_grpc

    server = Ankka.service().register(Marked).server()
    port = await server.start("127.0.0.1", 0)
    try:
        async with grpc.aio.insecure_channel(f"127.0.0.1:{port}") as channel:
            stub = discovery_pb2_grpc.DiscoveryStub(channel)  # type: ignore[no-untyped-call]
            with pytest.raises(grpc.aio.AioRpcError) as refused:
                await stub.Discover(discovery_pb2.SidecarInfo(protocol_version="1.24"))
            assert refused.value.code() == grpc.StatusCode.FAILED_PRECONDITION
            assert "need 1.25" in (refused.value.details() or "")
            spec = await stub.Discover(discovery_pb2.SidecarInfo(protocol_version="1.25"))
            assert spec.protocol_version == "1.26"
    finally:
        await server.stop()


class Changing(Endpoint):
    prefix = "/changing"
    acl = Acl.AUTHENTICATED

    @post("/order", changes_for_person=True)
    def order(self) -> str:
        return ""

    @post("/settings")
    def settings(self) -> str:
        return ""


class ChangingWhole(Endpoint):
    prefix = "/changing-whole"
    acl = Acl.AUTHENTICATED
    changes_for_person = True

    @post("/order")
    def order(self) -> str:
        return ""

    @post("/search", changes_for_person=False, only_reads=True)
    def search(self) -> str:
        return ""

    @socket("/socket")
    async def open(self, socket: Socket) -> None:
        return None


def test_the_mark_of_changing_for_a_person_is_sent_as_stated_and_left_out_when_unset() -> None:
    def marks(cls: type[Endpoint]) -> dict[str, bool | None]:
        routes = cls.to_endpoint().routes
        return {r.id: r.changes_for_person if r.HasField("changes_for_person") else None for r in routes}

    assert not Changing.to_endpoint().changes_for_person and ChangingWhole.to_endpoint().changes_for_person
    assert marks(Changing) == {"order": True, "settings": None}
    assert marks(ChangingWhole) == {"order": None, "search": False, "open": None}


def test_marks_that_contradict_each_other_are_refused_naming_the_route_and_both() -> None:
    with pytest.raises(RegistrationError, match="POST /both/a is marked as only reading and as changing for a person"):

        class Reads(Endpoint):
            prefix = "/both"
            acl = Acl.AUTHENTICATED

            @post("/a", only_reads=True, changes_for_person=True)
            def a(self) -> str:
                return ""

    with pytest.raises(
        RegistrationError, match="POST /both/a is marked as changing for a person and refuses acting services"
    ):

        class Refuses(Endpoint):
            prefix = "/both"
            acl = Acl.AUTHENTICATED
            refuses_acting = True

            @post("/a", changes_for_person=True)
            def a(self) -> str:
                return ""


def test_a_socket_route_marked_as_changing_for_a_person_is_refused() -> None:
    with pytest.raises(RegistrationError, match="a socket route cannot be marked as changing for a person"):

        class Live(Endpoint):
            prefix = "/live"
            acl = Acl.AUTHENTICATED

            @socket("/s", changes_for_person=True)
            async def s(self, socket: Socket) -> None:
                return None


@pytest.mark.parametrize("cls", [Changing, ChangingWhole])
def test_a_runtime_before_1_26_is_refused_a_service_that_changes_for_a_person(cls: type[Endpoint]) -> None:
    registry = Registry()
    registry.endpoints[cls.endpoint_id()] = cls
    refusal = changing_refusal(registry, "1.25")
    assert refusal is not None and "protocol 1.25" in refusal and "needs 1.26" in refusal and cls.__name__ in refusal
    assert changing_refusal(registry, "") is not None
    assert changing_refusal(registry, "1.26") is None


async def test_discovery_refuses_the_mark_before_1_26_and_tells_the_client_what_the_runtime_speaks() -> None:
    from ankka import Ankka
    from ankka._proto.ankka.protocol.v1 import discovery_pb2, discovery_pb2_grpc

    async def discovered(cls: type[Endpoint], runtime: str) -> tuple[grpc.StatusCode | None, str, str | None]:
        server = Ankka.service().register(cls).server()
        assert server.client._runtime_protocol is None
        port = await server.start("127.0.0.1", 0)
        try:
            async with grpc.aio.insecure_channel(f"127.0.0.1:{port}") as channel:
                stub = discovery_pb2_grpc.DiscoveryStub(channel)  # type: ignore[no-untyped-call]
                try:
                    await stub.Discover(discovery_pb2.SidecarInfo(protocol_version=runtime))
                except grpc.aio.AioRpcError as refused:
                    return refused.code(), refused.details() or "", None
                return None, "", server.client.with_metadata(TRACE)._runtime_protocol
        finally:
            await server.stop()

    code, said, _ = await discovered(Changing, "1.25")
    assert code == grpc.StatusCode.FAILED_PRECONDITION and "needs 1.26" in said
    assert await discovered(Changing, "1.26") == (None, "", "1.26")
    assert await discovered(Marked, "1.25") == (None, "", "1.25")


# ── Leaves, as the runtime is asked ──────────────────────────────────────────


class _Stub:
    """The sidecar's calls, each answering as scripted by name and keeping what it was sent."""

    def __init__(self, **replies: Any) -> None:
        self.replies = replies
        self.sent: list[Any] = []

    def __getattr__(self, name: str) -> Any:
        async def call(request: Any) -> Any:
            self.sent.append(request)
            reply = self.replies[name]
            if isinstance(reply, Exception):
                raise reply
            return reply

        return call


class _Client:
    def __init__(self, stub: _Stub, metadata: Metadata = TRACE, runtime: str | None = "1.26") -> None:
        self._stub = stub
        self._runtime_protocol = runtime
        self._metadata = metadata


def _leaves(runtime: str | None = "1.26", **replies: Any) -> tuple[Leaves, _Stub]:
    stub = _Stub(**replies)
    return Leaves(Services(_Client(stub, runtime=runtime))), stub  # type: ignore[arg-type]


TOKEN = client_pb2.LeaveTokenReply(token=client_pb2.TokenUnderLeave(token="t-1", expires_at_millis=BOUND_MILLIS))
ANSWER = endpoint_pb2.HttpResponse(status=200, content_type="text/plain", body=b"theirs")


async def test_a_leave_is_asked_for_with_its_terms() -> None:
    leaves, stub = _leaves(
        AskLeave=client_pb2.AskLeaveReply(asked=client_pb2.LeaveAsked(code="AB", address="https://c/l", open_until_millis=BOUND_MILLIS))
    )
    assert await leaves.ask("meeting-42", organizations=["acme"], lasts=timedelta(hours=2)) == LeaveRequest("AB", "https://c/l", BOUND)
    await leaves.ask("meeting-43")
    first, second = stub.sent
    assert (first.allows, list(first.organizations), first.reference, first.lasts_seconds) == ("read", ["acme"], "meeting-42", 7200)
    assert (list(second.organizations), second.HasField("lasts_seconds")) == ([], False)


ASKED = client_pb2.AskLeaveReply(asked=client_pb2.LeaveAsked(code="AB", open_until_millis=BOUND_MILLIS))


async def test_a_leave_that_allows_changes_is_asked_for_at_the_services_it_names() -> None:
    leaves, stub = _leaves(AskLeave=ASKED)
    at = [("shop", "orders"), ("shop", "core"), ("shop", "orders")]
    await leaves.ask(changes_at=at, reference="meeting-42", lasts=timedelta(minutes=10))
    await leaves.ask("meeting-43")
    first, second = stub.sent
    assert (first.allows, [(s.project, s.name) for s in first.services]) == ("change", at[:2])
    assert (first.reference, first.lasts_seconds, list(first.organizations)) == ("meeting-42", 600, [])
    assert (second.allows, list(second.services)) == ("read", [])


async def test_an_older_runtime_is_not_asked_for_a_leave_that_allows_changes() -> None:
    leaves, stub = _leaves(runtime="1.25", AskLeave=ASKED)
    for ask in (leaves.ask("m", changes_at=[("shop", "orders")]), leaves.ask("m", allows="change")):
        with pytest.raises(CommandError, match="needs protocol 1.26.*it speaks 1.25") as refused:
            await ask
        assert not isinstance(refused.value, LeaveRefused)
    assert stub.sent == []
    assert (await leaves.ask("m")).code == "AB"
    unknown, asked = _leaves(runtime=None, AskLeave=ASKED)
    await unknown.ask("m", changes_at=[("shop", "orders")])
    assert len(asked.sent) == 1


async def test_what_was_changed_is_counted_by_service() -> None:
    counted = client_pb2.ServiceChanges(project="shop", name="core", answered=2, refused=1)
    silent = client_pb2.ServiceChanges(project="shop", name="orders")
    leaves, stub = _leaves(LeaveChanges=client_pb2.LeaveChangesReply(services=[counted, silent]))
    assert await leaves.changes("l1") == (
        ServiceChanges(ServiceRef("shop", "core"), 2, 1),
        ServiceChanges(ServiceRef("shop", "orders"), 0, 0),
    )
    assert stub.sent[0].leave == "l1"


async def test_an_empty_choice_of_organizations_is_refused_and_not_sent_as_all_of_them() -> None:
    leaves, stub = _leaves()
    with pytest.raises(LeaveRefused, match="at least one organization") as refused:
        await leaves.ask("meeting-42", organizations=[])
    assert refused.value.code == ErrorCode.BAD_REQUEST and stub.sent == []


@pytest.mark.parametrize(
    ("standing", "outcome"),
    [
        (client_pb2.LeaveStanding(state=client_pb2.LEAVE_OPEN), LeaveOpen()),
        (client_pb2.LeaveStanding(state=client_pb2.LEAVE_DECLINED), LeaveDeclined()),
        (client_pb2.LeaveStanding(state=client_pb2.LEAVE_LAPSED), LeaveLapsed()),
        (
            client_pb2.LeaveStanding(
                state=client_pb2.LEAVE_GIVEN,
                leave="l1",
                person=client_pb2.LeavePerson(subject="ada", display="Ada"),
                bound_millis=BOUND_MILLIS,
            ),
            LeaveGiven("l1", LeavePerson("ada", "Ada"), BOUND, "read", ()),
        ),
        (
            client_pb2.LeaveStanding(
                state=client_pb2.LEAVE_GIVEN,
                leave="l1",
                person=client_pb2.LeavePerson(subject="ada"),
                bound_millis=BOUND_MILLIS,
                allows="change",
                services=[payload_pb2.ServiceRef(project="shop", name="core")],
            ),
            LeaveGiven("l1", LeavePerson("ada"), BOUND, "change", (ServiceRef("shop", "core"),)),
        ),
    ],
)
async def test_each_outcome_is_read(standing: client_pb2.LeaveStanding, outcome: object) -> None:
    leaves, _ = _leaves(LeaveOutcome=client_pb2.LeaveOutcomeReply(standing=standing))
    assert await leaves.outcome("AB") == outcome


async def test_a_state_the_sdk_does_not_know_is_a_fault() -> None:
    leaves, _ = _leaves(LeaveOutcome=client_pb2.LeaveOutcomeReply(standing=client_pb2.LeaveStanding()))
    with pytest.raises(CommandError, match="does not know"):
        await leaves.outcome("AB")


async def test_a_token_is_read_and_never_printed() -> None:
    leaves, _ = _leaves(LeaveToken=TOKEN)
    token = await leaves.token("l1")
    assert (token.value, token.expires_at) == ("t-1", BOUND)
    assert "t-1" not in repr(token)


async def test_reads_are_counted_and_a_leave_is_ended() -> None:
    leaves, stub = _leaves(
        LeaveReads=client_pb2.LeaveReadsReply(readings=[client_pb2.LeaveReading(reading="GET /projects/shop", answered=2, refused=1)]),
        EndLeave=client_pb2.EndLeaveReply(),
    )
    assert await leaves.reads("l1") == (LeaveReading("GET /projects/shop", 2, 1),)
    await leaves.end("l1")
    assert [r.leave for r in stub.sent] == ["l1", "l1"]


async def test_a_call_under_a_leave_carries_its_token_and_no_other_authorization() -> None:
    leaves, stub = _leaves(LeaveToken=TOKEN, Request=client_pb2.ServiceReply(response=ANSWER))
    acting = leaves.acting("l1")
    given = [("authorization", "Bearer mine"), ("X-One", "1")]
    assert await acting.service("orders").get_text("/orders", headers=given) == "theirs"
    await acting.service("orders", project="shop").get_text("/orders")
    # A token is asked for at each call: the runtime is what keeps one.
    assert [type(r).__name__ for r in stub.sent] == ["LeaveTokenRequest", "ServiceRequest"] * 2
    call, across = stub.sent[1], stub.sent[3]
    assert [(h.name, h.value) for h in call.headers] == [("X-One", "1"), ("Authorization", "Bearer t-1")]
    assert (call.service, call.HasField("project")) == ("orders", False)
    assert (across.service, across.project) == ("orders", "shop")


async def test_the_control_plane_is_read_under_a_leave_whatever_it_answers() -> None:
    refusal = endpoint_pb2.HttpResponse(status=403, content_type="application/json", body=b"{}")
    leaves, stub = _leaves(ControlPlaneRead=client_pb2.ControlPlaneReadReply(response=refusal))
    answer = await leaves.acting("l1").control_plane.get("/projects/shop?x=1")
    assert (answer.status, answer.text) == (403, "{}")
    assert (stub.sent[0].leave, stub.sent[0].path) == ("l1", "/projects/shop?x=1")


CALLS: dict[str, tuple[Any, Any]] = {
    "AskLeave": (client_pb2.AskLeaveReply, lambda x: x.ask("m")),
    "LeaveOutcome": (client_pb2.LeaveOutcomeReply, lambda x: x.outcome("AB")),
    "LeaveToken": (client_pb2.LeaveTokenReply, lambda x: x.token("l1")),
    "EndLeave": (client_pb2.EndLeaveReply, lambda x: x.end("l1")),
    "LeaveReads": (client_pb2.LeaveReadsReply, lambda x: x.reads("l1")),
    "LeaveChanges": (client_pb2.LeaveChangesReply, lambda x: x.changes("l1")),
    "ControlPlaneRead": (client_pb2.ControlPlaneReadReply, lambda x: x.acting("l1").control_plane.get("/p")),
}


@pytest.mark.parametrize("name", CALLS)
async def test_every_call_carries_the_handlers_metadata_and_reports_each_way_it_fails(name: str) -> None:
    reply, call = CALLS[name]
    refusal = payload_pb2.Error(message="the leave was ended by the person", code=payload_pb2.CONFLICT)
    leaves, stub = _leaves(**{name: reply(error=refusal)})
    with pytest.raises(LeaveRefused) as refused:
        await call(leaves)
    assert (refused.value.reason, refused.value.code) == ("the leave was ended by the person", ErrorCode.CONFLICT)
    assert Metadata.from_pb(stub.sent[0].metadata) == TRACE

    out, _ = _leaves(**{name: reply(error=payload_pb2.Error(message="out", code=payload_pb2.UNAVAILABLE))})
    with pytest.raises(LeavesUnavailable, match="out"):
        await call(out)

    fault, _ = _leaves(**{name: reply(error=payload_pb2.Error(message="broke", code=payload_pb2.INTERNAL))})
    with pytest.raises(CommandError, match="broke") as broke:
        await call(fault)
    assert type(broke.value) is CommandError

    old = grpc.aio.AioRpcError(grpc.StatusCode.UNIMPLEMENTED, grpc.aio.Metadata(), grpc.aio.Metadata(), "Method not found")
    before, _ = _leaves(**{name: old})
    with pytest.raises(CommandError, match="needs protocol 1.26" if name == "LeaveChanges" else "needs protocol 1.25") as too_old:
        await call(before)
    assert not isinstance(too_old.value, LeaveRefused)


# ── Who has leaves ───────────────────────────────────────────────────────────


def test_leaves_are_reached_where_services_are_and_nowhere_else() -> None:
    for cls in (Consumer, GraphConsumer, TimedAction, Agent, AutonomousAgent, Endpoint, McpEndpoint, Workflow):
        assert hasattr(cls, "leaves"), f"{cls.__name__} must have leaves"
    for cls in (EventSourcedEntity, KeyValueEntity, View, CommandContext):
        assert not hasattr(cls, "leaves"), f"{cls.__name__} must have no leaves"


async def test_a_component_asks_with_the_metadata_of_the_handler_it_runs() -> None:
    stub = _Stub(LeaveToken=TOKEN)
    for kind in (Consumer, TimedAction, Agent, AutonomousAgent, GraphConsumer):
        await kind(_Client(stub)).leaves.token("l1")  # type: ignore[arg-type,call-arg]
    assert [Metadata.from_pb(r.metadata) for r in stub.sent] == [TRACE] * 5


class Reader(Workflow[str]):
    component_id = "reader"
    state_codec = json_codec(str, "reader-state")

    def empty_state(self) -> str:
        return ""

    @command("start")
    def start(self, leave: str) -> WorkflowEffect[str, Done]:
        return self.effects.update_state("").then_transition_to("read", leave).then_reply(lambda _: DONE)

    @step("read")
    async def read(self, leave: str) -> WorkflowStepEffect[str]:
        return self.step_effects.update_state(await self.leaves.acting(leave).service("orders").get_text("/orders")).then_end()


def test_a_workflow_acts_for_a_person_in_a_step_and_not_in_a_command() -> None:
    kit = WorkflowTestKit.of(Reader, "r1")
    leaves = ScriptedLeaves(ScriptedServices().answer("orders", lambda _: ScriptedServices.text("theirs")))
    kit.workflow.leaves = leaves
    leave = leaves.give(asyncio.run(leaves.ask("meeting-42")).code, "ada")
    kit.call("start", leave)
    kit.run_until_end()
    assert kit.state == "theirs"
    with pytest.raises(CommandError, match="in a step"):
        kit.workflow.leaves


# ── The test kits ────────────────────────────────────────────────────────────


async def test_scripted_leaves_are_answered_by_the_test() -> None:
    leaves = ScriptedLeaves().answer_control_plane(lambda path: ScriptedServices.json(f'"{path}"'))
    codes = [(await leaves.ask(f"m-{n}", organizations=["acme"])).code for n in range(3)]
    assert [(a.reference, a.organizations) for a in leaves.asked] == [(f"m-{n}", ("acme",)) for n in range(3)]
    leave = leaves.give(codes[0], "ada", display="Ada")
    leaves.decline(codes[1])
    leaves.lapse(codes[2])
    given = await leaves.outcome(codes[0])
    assert isinstance(given, LeaveGiven) and (given.leave, given.person) == (leave, LeavePerson("ada", "Ada"))
    assert (await leaves.outcome(codes[1]), await leaves.outcome(codes[2])) == (LeaveDeclined(), LeaveLapsed())
    assert (await leaves.acting(leave).control_plane.get("/projects")).text == '"/projects"'
    leaves.end_as_person(leave)
    await leaves.end(leave)  # ending one that has ended says nothing
    with pytest.raises(LeaveRefused, match="ended by the person"):
        await leaves.acting(leave).service("orders").get_text("/orders")
    with pytest.raises(LeaveRefused, match="no such leave"):
        await leaves.token("other")
    leaves.unavailable = True
    with pytest.raises(LeavesUnavailable):
        await leaves.ask("m-4")


async def test_scripted_leaves_that_allow_changes_are_given_declined_and_ended() -> None:
    at = [("shop", "orders")]
    services = ScriptedServices().answer("orders", lambda _: ScriptedServices.text("placed"), project="shop")
    leaves = ScriptedLeaves(services).answer_control_plane(lambda _: ScriptedServices.text("read"))
    given, declined, reading = [
        (await leaves.ask("m", changes_at=c)).code for c in (at, at, None)
    ]
    assert [(a.allows, a.services) for a in leaves.asked] == [("change", (("shop", "orders"),))] * 2 + [("read", ())]
    leave = leaves.give(given, "ada")
    outcome = await leaves.outcome(given)
    assert isinstance(outcome, LeaveGiven) and (outcome.allows, outcome.services) == ("change", (("shop", "orders"),))
    now = datetime.now(timezone.utc)
    assert outcome.bound - now <= timedelta(hours=1)
    assert (await leaves.token(leave)).expires_at - now <= timedelta(minutes=2)
    leaves.decline(declined)
    assert await leaves.outcome(declined) == LeaveDeclined()

    acting = leaves.acting(leave)
    assert (await acting.service("orders", project="shop").request("POST", "/orders")).text == "placed"
    with pytest.raises(LeaveRefused, match="opens nothing of the control plane"):
        await acting.control_plane.get("/projects")
    assert await leaves.changes(leave) == (ServiceChanges(ServiceRef("shop", "orders"), 0, 0),)
    with pytest.raises(LeaveRefused, match="no such leave"):
        await leaves.changes(leaves.give(reading, "ada"))
    leaves.end_as_person(leave)
    with pytest.raises(LeaveRefused, match="ended by the person"):
        await acting.service("orders", project="shop").request("POST", "/orders")


@pytest.mark.parametrize(
    ("terms", "why"),
    [
        ({"changes_at": []}, "names the services"),
        ({"changes_at": [("shop", f"s{n}") for n in range(11)]}, "at most 10"),
        ({"changes_at": [("platform", "controlplane")]}, "cannot name the control plane"),
        ({"changes_at": [("shop", "orders")], "organizations": ["acme"]}, "states no reach"),
        ({"allows": "own"}, "allows 'read' or 'change'"),
    ],
)
async def test_scripted_leaves_refuse_terms_the_control_plane_refuses(terms: dict[str, Any], why: str) -> None:
    leaves = ScriptedLeaves()
    with pytest.raises(LeaveRefused, match=why) as refused:
        await leaves.ask("m", **terms)
    assert refused.value.code == ErrorCode.BAD_REQUEST and leaves.asked == []


def test_the_integration_kit_knows_which_service_it_starts() -> None:
    from ankka import Ankka

    assert AnkkaTestKit(Ankka.service(), "unused").service_ref == ("local", "ankka-test")
    env = {"ANKKA_SERVICE_PROJECT": "shop", "ANKKA_SERVICE_NAME": "orders"}
    assert str(AnkkaTestKit(Ankka.service(), "unused", env=env).service_ref) == "shop/orders"


def test_the_integration_kits_headers_name_a_person_and_an_acting_service() -> None:
    from ankka import Ankka

    kit = AnkkaTestKit(Ankka.service(), "unused", env={"ANKKA_LOCAL_CALLER_TOKEN": "tok"})

    def said(headers: dict[str, str]) -> Any:
        token, encoded = headers["X-Ankka-Local-Principal"].split(" ")
        assert token == "tok" and "=" not in encoded
        return json.loads(base64.urlsafe_b64decode(encoded + "=" * (-len(encoded) % 4)))

    assert said(kit.person_headers("ada")) == {"subject": "ada", "issuer": "ankka"}
    assert said(kit.person_headers("ada", name="Ada", roles={"b", "a"}, claims={"tier": "gold"}, issuer=None)) == {
        "subject": "ada", "name": "Ada", "roles": ["a", "b"], "claims": {"tier": "gold"},
    }
    assert said(kit.acting_headers("ada", "meetings", "smith", "meeting-42")) == {
        "subject": "ada",
        "issuer": "ankka",
        "acting": {
            "project": "meetings", "service": "smith", "leave": "leave-meeting-42", "reference": "meeting-42", "allows": "read",
        },
    }
    changing = said(kit.acting_headers("ada", "meetings", "smith", "meeting-42", changes_at=[("shop", "core")]))["acting"]
    assert (changing["allows"], changing["services"]) == ("change", [{"project": "shop", "name": "core"}])
    full = Principal("ada", email="ada@example.com", email_verified=True)
    assert said({"X-Ankka-Local-Principal": f"tok {encode_principal(full)}"}) == {
        "subject": "ada", "email": "ada@example.com", "emailVerified": True,
    }
