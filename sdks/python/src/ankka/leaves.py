"""Acting for a person, with their leave (protocol 1.25).

The service asks for a leave and shows the person the code it is given; once they give it, the
service reads as them, never more than they may read, until the leave ends. Offered wherever
``services`` is, as ``self.leaves``: to endpoints, workflow steps, consumers, timed actions and
agents, and not to an entity or a view. The service's descriptor must declare ``actsForPeople``.

A leave that allows changes (protocol 1.26) names the services it allows them at. There, and nowhere
else, it opens what the person reads and the routes marked ``changes_for_person``.

What the control plane refuses is a ``LeaveRefused`` in its words; where none is reachable, or it
does not answer, a ``LeavesUnavailable``. Both are a ``CommandError``, so a route that catches
neither answers with the refusal's own status.
"""

from __future__ import annotations

from collections.abc import Awaitable, Callable, Sequence
from dataclasses import dataclass, field
from datetime import datetime, timedelta, timezone
from typing import Any, NoReturn, TypeVar

import grpc

from ankka._proto.ankka.protocol.v1 import client_pb2, payload_pb2
from ankka.client import CommandError, _error
from ankka.context import ServiceRef
from ankka.effects.common import Error, ErrorCode
from ankka.start_from import older_than
from ankka.services import ScriptedServices, ServiceClient, ServiceResponse, Services

R = TypeVar("R")

LEAVES_SINCE = "1.25"
CHANGING_SINCE = "1.26"
"""The protocol version whose runtimes know a leave that allows changes, and count what was changed."""


class LeaveRefused(CommandError):
    """The control plane refused, for ``reason``, in its words."""

    @property
    def reason(self) -> str:
        return self.error.message

    @property
    def code(self) -> ErrorCode:
        return self.error.code


class LeavesUnavailable(CommandError):
    """No control plane is configured, or it did not answer."""

    @property
    def reason(self) -> str:
        return self.error.message


@dataclass(frozen=True)
class LeaveRequest:
    """A leave asked for: the code the person answers, and the page where they answer it, when the
    installation has a console. Show the code to the person and do not keep it."""

    code: str
    address: str | None
    open_until: datetime


@dataclass(frozen=True)
class LeavePerson:
    """The person who gave a leave."""

    subject: str
    display: str | None = None


@dataclass(frozen=True)
class LeaveOpen:
    """Nobody has answered yet."""


@dataclass(frozen=True)
class LeaveGiven:
    """``leave`` is what every other call names; ``bound`` is when it ends by itself. It ``allows``
    ``"read"`` or ``"change"``, the second at ``services``."""

    leave: str
    person: LeavePerson
    bound: datetime
    allows: str = "read"
    services: tuple[ServiceRef, ...] = ()


@dataclass(frozen=True)
class LeaveDeclined:
    """The person said no."""


@dataclass(frozen=True)
class LeaveLapsed:
    """Nobody answered in time."""


LeaveOutcome = LeaveOpen | LeaveGiven | LeaveDeclined | LeaveLapsed
"""What became of a request for a leave."""


@dataclass(frozen=True)
class LeaveToken:
    """A token under a leave, to send as a bearer."""

    value: str = field(repr=False)
    expires_at: datetime


@dataclass(frozen=True)
class LeaveReading:
    """One thing read under a leave, ``GET /projects/shop``, and how often it was answered or refused."""

    reading: str
    answered: int
    refused: int


@dataclass(frozen=True)
class ServiceChanges:
    """What ``service`` was asked to change under a leave: how often it did, and how often it or the
    leave refused. A failure of the service is neither."""

    service: ServiceRef
    answered: int
    refused: int


def _moment(millis: int) -> datetime:
    return datetime.fromtimestamp(millis / 1000, tz=timezone.utc)


def _raise(pb: payload_pb2.Error) -> NoReturn:
    error = _error(pb)
    if error.code == ErrorCode.UNAVAILABLE:
        raise LeavesUnavailable(error)
    if error.code == ErrorCode.INTERNAL:  # a fault of the runtime's: the control plane refused nothing
        raise CommandError(error)
    raise LeaveRefused(error)


def _nothing(what: str) -> CommandError:
    return CommandError(Error(f"the runtime answered {what} with nothing", ErrorCode.INTERNAL))


def _too_old(because: str, what: str = "act for a person", since: str = LEAVES_SINCE) -> CommandError:
    from ankka.service import PROTOCOL_VERSION

    return CommandError(
        Error(
            f"the runtime beside this process cannot {what}, which needs protocol "
            f"{since} (this SDK speaks {PROTOCOL_VERSION}): {because}",
            ErrorCode.INTERNAL,
        )
    )


async def _asked(call: Awaitable[R], what: str = "act for a person", since: str = LEAVES_SINCE) -> R:
    try:
        return await call
    except grpc.aio.AioRpcError as failure:
        if failure.code() == grpc.StatusCode.UNIMPLEMENTED:
            raise _too_old(failure.details() or "", what, since) from failure
        raise


class ActingControlPlane:
    """The control plane, read for a person: any ``GET`` route of it they may read."""

    def __init__(self, read: Callable[[str], Awaitable[ServiceResponse]]) -> None:
        self._read = read

    async def get(self, path: str) -> ServiceResponse:
        """``path`` with its query, ``/projects/shop``. Answers whatever the control plane does, a
        refusal included, whose status and body say why."""
        return await self._read(path)


class ActingClients:
    """Clients whose requests carry a token under one leave."""

    def __init__(self, leaves: Leaves, leave: str) -> None:
        self._leaves = leaves
        self.leave = leave

    def service(self, name: str, *, project: str | None = None) -> ServiceClient:
        """A service in this service's own project, or in ``project``. One in another project needs
        no grant to this service: it admits the person."""
        return ServiceClient(self._send, name, project)

    @property
    def control_plane(self) -> ActingControlPlane:
        """The control plane, as the person may read it. A leave that allows changes opens nothing of
        it: a read under one is a ``LeaveRefused``."""
        return ActingControlPlane(lambda path: self._leaves._read_control_plane(self.leave, path))

    async def _send(
        self,
        client: ServiceClient,
        method: str,
        path: str,
        body: bytes | None,
        content_type: str | None,
        headers: tuple[tuple[str, str], ...],
    ) -> ServiceResponse:
        # The runtime keeps the token until ten seconds before its life ends, so each call asks for it.
        token = await self._leaves.token(self.leave)
        # The leave says who the request is for, so an Authorization given beside it is not sent.
        rest = tuple((k, v) for k, v in headers if k.lower() != "authorization")
        bearer = ("Authorization", f"Bearer {token.value}")
        return await self._leaves._services._send(client, method, path, body, content_type, (*rest, bearer))


class Leaves:
    """Asks for people's leave and acts under it, through the runtime: ``self.leaves``.

    Every call carries the metadata of the handler that is running, as a call to another service does.
    """

    def __init__(self, services: Services) -> None:
        self._services = services

    @property
    def _stub(self) -> Any:
        return self._services._client._stub

    def _metadata_pb(self) -> payload_pb2.Metadata:
        return self._services._current_metadata().to_pb()

    async def ask(
        self,
        reference: str,
        *,
        organizations: Sequence[str] | None = None,
        lasts: timedelta | None = None,
        allows: str = "read",
        changes_at: Sequence[tuple[str, str]] | None = None,
    ) -> LeaveRequest:
        """Asks a person's leave, under a code that is open for ten minutes. ``reference`` is the
        service's own word for what the leave is for: the person is shown it, and every record of an
        act under the leave names it. ``organizations`` are those it reaches, omitted for every one
        the person is a member of; ``lasts`` is how long it lasts from when it is given, omitted for
        as long as the installation allows.

        The leave is read only unless ``changes_at`` names services, one to ten, each by its project
        and its name: ``changes_at=[("shop", "orders")]``. Then it lets this service change there what
        the person may, at the routes marked ``changes_for_person``, and read there; it opens nothing
        anywhere else, and takes no ``organizations``. It needs protocol 1.26 of the runtime."""
        if changes_at is not None:
            allows = "change"
        services = tuple(dict.fromkeys(ServiceRef(*s) for s in changes_at or ()))
        if organizations is not None and not organizations:
            # The protocol reads no organizations as every one of them, so an empty choice is
            # refused here, in the control plane's words, and not sent as the widest there is.
            raise LeaveRefused(
                Error(
                    "name at least one organization, or none at all for every organization of the person",
                    ErrorCode.BAD_REQUEST,
                )
            )
        return await self._ask(reference, tuple(organizations or ()), lasts, allows, services)

    async def _ask(
        self,
        reference: str,
        organizations: tuple[str, ...],
        lasts: timedelta | None,
        allows: str,
        services: tuple[ServiceRef, ...],
    ) -> LeaveRequest:
        if allows == "change":
            # An older runtime reads no services. One this process has not been discovered by is
            # asked: the control plane refuses a leave that allows changes and names no service.
            spoken = self._services._client._runtime_protocol
            if spoken is not None and older_than(spoken, (1, 26)):
                raise _too_old(f"it speaks {spoken}", "ask for a leave that allows changes", CHANGING_SINCE)
        request = client_pb2.AskLeaveRequest(
            allows=allows,
            organizations=organizations,
            reference=reference,
            metadata=self._metadata_pb(),
            services=[payload_pb2.ServiceRef(project=s.project, name=s.name) for s in services],
        )
        if lasts is not None:
            request.lasts_seconds = int(lasts.total_seconds())
        reply = await _asked(self._stub.AskLeave(request))
        which = reply.WhichOneof("reply")
        if which == "error":
            _raise(reply.error)
        if which != "asked":
            raise _nothing("a request for a leave")
        asked = reply.asked
        return LeaveRequest(asked.code, asked.address if asked.HasField("address") else None, _moment(asked.open_until_millis))

    async def outcome(self, code: str) -> LeaveOutcome:
        """What became of a request this service made."""
        reply = await _asked(self._stub.LeaveOutcome(client_pb2.LeaveOutcomeRequest(code=code, metadata=self._metadata_pb())))
        which = reply.WhichOneof("reply")
        if which == "error":
            _raise(reply.error)
        if which != "standing":
            raise _nothing("what became of a leave")
        standing = reply.standing
        if standing.state == client_pb2.LEAVE_OPEN:
            return LeaveOpen()
        if standing.state == client_pb2.LEAVE_GIVEN:
            person = standing.person
            return LeaveGiven(
                standing.leave,
                LeavePerson(person.subject, person.display if person.HasField("display") else None),
                _moment(standing.bound_millis),
                standing.allows or "read",  # an older runtime says nothing, and knows no other
                tuple(ServiceRef(s.project, s.name) for s in standing.services),
            )
        if standing.state == client_pb2.LEAVE_DECLINED:
            return LeaveDeclined()
        if standing.state == client_pb2.LEAVE_LAPSED:
            return LeaveLapsed()
        raise CommandError(Error(f"a leave's state the SDK does not know: {standing.state}", ErrorCode.INTERNAL))

    async def token(self, leave: str) -> LeaveToken:
        """A token under a leave, to send as a bearer. It lives five minutes, or one under a
        leave that allows changes; the runtime keeps one and hands it out again until ten seconds
        before its life ends, so do not keep it. ``acting`` takes and sends it for you."""
        reply = await _asked(self._stub.LeaveToken(client_pb2.LeaveTokenRequest(leave=leave, metadata=self._metadata_pb())))
        which = reply.WhichOneof("reply")
        if which == "error":
            _raise(reply.error)
        if which != "token":
            raise _nothing("a token under a leave")
        return LeaveToken(reply.token.token, _moment(reply.token.expires_at_millis))

    async def end(self, leave: str) -> None:
        """Ends a leave this service was given. Ending one that has ended says nothing."""
        reply = await _asked(self._stub.EndLeave(client_pb2.EndLeaveRequest(leave=leave, metadata=self._metadata_pb())))
        if reply.HasField("error"):
            _raise(reply.error)

    async def reads(self, leave: str) -> tuple[LeaveReading, ...]:
        """How often each thing was read on the control plane under a leave, answered and refused."""
        reply = await _asked(self._stub.LeaveReads(client_pb2.LeaveReadsRequest(leave=leave, metadata=self._metadata_pb())))
        if reply.HasField("error"):
            _raise(reply.error)
        return tuple(LeaveReading(r.reading, r.answered, r.refused) for r in reply.readings)

    async def changes(self, leave: str) -> tuple[ServiceChanges, ...]:
        """How often each service a leave names answered and refused a change under it, one entry for
        every service named. Each tells of a change some ten seconds after it, and what an instance
        had not told yet is lost if it stops without warning. Refused, as a leave that is none, of a
        read-only one."""
        reply = await _asked(
            self._stub.LeaveChanges(client_pb2.LeaveChangesRequest(leave=leave, metadata=self._metadata_pb())),
            "say what was changed under a leave",
            CHANGING_SINCE,
        )
        if reply.HasField("error"):
            _raise(reply.error)
        return tuple(ServiceChanges(ServiceRef(s.project, s.name), s.answered, s.refused) for s in reply.services)

    def acting(self, leave: str) -> ActingClients:
        """Clients whose requests are made for the person who gave the leave."""
        return ActingClients(self, leave)

    async def _read_control_plane(self, leave: str, path: str) -> ServiceResponse:
        reply = await _asked(
            self._stub.ControlPlaneRead(
                client_pb2.ControlPlaneReadRequest(leave=leave, path=path, metadata=self._metadata_pb())
            )
        )
        which = reply.WhichOneof("reply")
        if which == "error":
            _raise(reply.error)
        if which != "response":
            raise _nothing("a read of the control plane")
        r = reply.response
        return ServiceResponse(r.status, r.content_type, bytes(r.body), tuple((h.name, h.value) for h in r.headers))


# ── For unit tests ───────────────────────────────────────────────────────────


@dataclass(frozen=True)
class AskedLeave:
    """A leave a service under test asked for, and the code that answers it."""

    code: str
    reference: str
    organizations: tuple[str, ...] | None = None
    lasts: timedelta | None = None
    allows: str = "read"
    services: tuple[ServiceRef, ...] = ()


_NOT_OPEN = "no leave request is open to you under that code"
_NO_SUCH_LEAVE = "no such leave"


class ScriptedLeaves(Leaves):
    """Leaves for a unit test, assigned as ``component.leaves``: the test answers each request for
    the person (``give``, ``decline``, ``lapse``) and may end a leave as them (``end_as_person``).
    A call under a leave goes to ``services``, whose recorded request carries ``Bearer`` and the
    leave's token, ``token-<leave>``. ``unavailable = True`` plays a control plane that is out."""

    def __init__(self, services: ScriptedServices | None = None) -> None:
        super().__init__(services if services is not None else ScriptedServices())
        self.asked: list[AskedLeave] = []
        self.unavailable = False
        self._outcomes: dict[str, LeaveOutcome] = {}
        self._ended: dict[str, str] = {}  # every leave given, and who ended it; empty while it stands
        self._control_plane: Callable[[str], ServiceResponse] | None = None

    # What the test says.

    def give(self, code: str, person: str, *, display: str | None = None) -> str:
        """Gives the leave asked for under ``code``, as ``person``; answers the leave's id."""
        self._open(code)
        leave = f"leave-{code}"
        terms = self._terms(code)
        longest = timedelta(hours=1 if terms.allows == "change" else 8)
        bound = datetime.now(timezone.utc) + (terms.lasts or longest)
        self._outcomes[code] = LeaveGiven(leave, LeavePerson(person, display), bound, terms.allows, terms.services)
        self._ended[leave] = ""
        return leave

    def decline(self, code: str) -> None:
        self._open(code)
        self._outcomes[code] = LeaveDeclined()

    def lapse(self, code: str) -> None:
        """Lets the request's ten minutes pass."""
        self._open(code)
        self._outcomes[code] = LeaveLapsed()

    def end_as_person(self, leave: str) -> None:
        self._close(leave, "person")

    def answer_control_plane(self, handler: Callable[[str], ServiceResponse]) -> ScriptedLeaves:
        """How the control plane answers a read under a leave, given its path."""
        self._control_plane = handler
        return self

    # What the component asks.

    async def _ask(
        self,
        reference: str,
        organizations: tuple[str, ...],
        lasts: timedelta | None,
        allows: str,
        services: tuple[ServiceRef, ...],
    ) -> LeaveRequest:
        self._reached()
        wrong: str | None = None
        if allows not in ("read", "change"):
            wrong = "a leave allows 'read' or 'change'"
        elif allows == "change" and not services:
            wrong = "a leave that allows changes names the services it allows them at"
        elif len(services) > 10:
            wrong = "a leave names at most 10 services"
        elif any(s.project == "platform" for s in services):
            wrong = "a leave cannot name the control plane"
        elif allows == "change" and organizations:
            wrong = "a leave that allows changes states no reach"
        elif not reference.strip():
            wrong = "a leave needs a reference: the service's own word for what it is for"
        if wrong is not None:
            raise LeaveRefused(Error(wrong, ErrorCode.BAD_REQUEST))
        code = f"code-{len(self.asked) + 1}"
        self.asked.append(AskedLeave(code, reference, organizations or None, lasts, allows, services))
        self._outcomes[code] = LeaveOpen()
        return LeaveRequest(code, None, datetime.now(timezone.utc) + timedelta(minutes=10))

    async def outcome(self, code: str) -> LeaveOutcome:
        self._reached()
        if code not in self._outcomes:
            raise LeaveRefused(Error(_NOT_OPEN, ErrorCode.NOT_FOUND))
        return self._outcomes[code]

    async def token(self, leave: str) -> LeaveToken:
        self._reached()
        if self._ending(leave):
            raise LeaveRefused(Error(f"the leave was ended by the {self._ended[leave]}", ErrorCode.CONFLICT))
        life = timedelta(minutes=1 if self._given(leave).allows == "change" else 5)
        return LeaveToken(f"token-{leave}", datetime.now(timezone.utc) + life)

    async def end(self, leave: str) -> None:
        self._reached()
        self._close(leave, "service")

    async def reads(self, leave: str) -> tuple[LeaveReading, ...]:
        """Always empty: a unit test's component reads a script, which counts nothing."""
        self._reached()
        self._ending(leave)
        return ()

    async def changes(self, leave: str) -> tuple[ServiceChanges, ...]:
        """Every service the leave names, with nothing counted: a unit test's services are a script."""
        self._reached()
        self._ending(leave)
        given = self._given(leave)
        if given.allows != "change":
            raise LeaveRefused(Error(_NO_SUCH_LEAVE, ErrorCode.NOT_FOUND))
        return tuple(ServiceChanges(s, 0, 0) for s in given.services)

    async def _read_control_plane(self, leave: str, path: str) -> ServiceResponse:
        await self.token(leave)
        if self._given(leave).allows == "change":
            raise LeaveRefused(
                Error("a leave that allows changes opens nothing of the control plane", ErrorCode.FORBIDDEN)
            )
        if self._control_plane is None:
            raise AssertionError(
                f"the test read '{path}' on the control plane, and nothing is scripted for it: "
                "script it with answer_control_plane(lambda path: ScriptedServices.json(...))"
            )
        return self._control_plane(path)

    def _reached(self) -> None:
        if self.unavailable:
            raise LeavesUnavailable(Error("scripted as unavailable", ErrorCode.UNAVAILABLE))

    def _terms(self, code: str) -> AskedLeave:
        return next(a for a in self.asked if a.code == code)

    def _given(self, leave: str) -> LeaveGiven:
        return next(o for o in self._outcomes.values() if isinstance(o, LeaveGiven) and o.leave == leave)

    def _open(self, code: str) -> None:
        if not isinstance(self._outcomes.get(code), LeaveOpen):
            raise LeaveRefused(Error(_NOT_OPEN, ErrorCode.NOT_FOUND))

    def _ending(self, leave: str) -> str:
        if leave not in self._ended:
            raise LeaveRefused(Error(_NO_SUCH_LEAVE, ErrorCode.NOT_FOUND))
        return self._ended[leave]

    def _close(self, leave: str, how: str) -> None:
        if not self._ending(leave):
            self._ended[leave] = how


__all__ = [
    "CHANGING_SINCE",
    "LEAVES_SINCE",
    "ActingClients",
    "ActingControlPlane",
    "AskedLeave",
    "LeaveDeclined",
    "LeaveGiven",
    "LeaveLapsed",
    "LeaveOpen",
    "LeaveOutcome",
    "LeavePerson",
    "LeaveReading",
    "LeaveRefused",
    "LeaveRequest",
    "LeaveToken",
    "Leaves",
    "LeavesUnavailable",
    "ScriptedLeaves",
    "ServiceChanges",
]
