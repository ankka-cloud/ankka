"""HTTP endpoints, declared here and served by the sidecar.

A subclass declares ``prefix`` and ``acl`` and decorates methods with ``@get("/{cart_id}")``,
``@post(...)``, ``@put``, ``@delete``, ``@patch``, ``@sse`` or ``@socket``. Path parameters bind by name from
the template; one further typed parameter is the body; the return value is encoded with its
type's default codec. The process never binds an HTTP port: the sidecar's router matches the
route, applies the ACL and forwards the request.
"""

from __future__ import annotations

import inspect
import re
import typing
from collections.abc import AsyncIterator, Awaitable, Callable
from contextvars import ContextVar
from dataclasses import dataclass, replace
from typing import Any, ClassVar, get_type_hints

from ankka._proto.ankka.protocol.v1 import discovery_pb2, payload_pb2
from ankka.codec import Codec, Done, default_codec_for
from ankka.context import RequestContext
from ankka.event_sourced_entity import RegistrationError
from ankka.client_keys import HasClientKeys
from ankka.secrets import HasSecrets
from ankka.storage import HasStorage
from ankka.erasures import HasErasures
from ankka.services import HasServices


@dataclass(frozen=True)
class CallerMatcher:
    """One kind of caller an ``Acl.allow_callers`` admits; build one through ``Callers``."""

    kind: str  # "internet" | "service" | "any_in_project" | "self" | "granted"
    name: str | None = None
    project: str | None = None  # None on a named service: this service's own project

    def to_pb(self) -> discovery_pb2.CallerMatcher:
        empty = payload_pb2.Empty()
        if self.kind == "internet":
            return discovery_pb2.CallerMatcher(internet=empty)
        if self.kind == "any_in_project":
            return discovery_pb2.CallerMatcher(any_in_project=empty)
        if self.kind == "self":
            return discovery_pb2.CallerMatcher(self=empty)
        if self.kind == "granted":
            return discovery_pb2.CallerMatcher(granted=empty)
        named = discovery_pb2.NamedService(name=self.name or "")
        if self.project is not None:
            named.project = self.project
        return discovery_pb2.CallerMatcher(service=named)


class Callers:
    """The callers an endpoint can name: ``Acl.allow_callers(Callers.internet, Callers.service("orders"))``."""

    internet: ClassVar[CallerMatcher] = CallerMatcher("internet")
    any_in_project: ClassVar[CallerMatcher] = CallerMatcher("any_in_project")
    # ``self`` would shadow the conventional first parameter everywhere this is used; ``self_`` does not.
    self_: ClassVar[CallerMatcher] = CallerMatcher("self")
    # Whoever this service's project has granted the route to: a service of another project, or a
    # registered machine. A route that does not name this can never be granted (protocol 1.15).
    granted: ClassVar[CallerMatcher] = CallerMatcher("granted")

    @staticmethod
    def service(name: str, *, project: str | None = None) -> CallerMatcher:
        """A named service — in this service's own project unless ``project`` names another."""
        return CallerMatcher("service", name=name, project=project)


@dataclass(frozen=True)
class Acl:
    """Who may call an endpoint or a route.

    ``Acl.ALLOW_ALL``, ``Acl.DENY_ALL`` and ``Acl.AUTHENTICATED`` as before, and
    ``Acl.allow_callers(...)`` for only the callers named. In a cluster the caller is read from the
    certificate the platform issued the calling workload, never from the request; outside a cluster
    every caller is ``LocalCaller`` and ``allow_callers`` admits it.
    """

    kind: discovery_pb2.Endpoint.Acl
    callers: tuple[CallerMatcher, ...] = ()
    # An MCP endpoint's two more (protocol 1.20): a client key issued for the endpoint, and any of
    # several. An ordinary endpoint refuses both, which the protocol's endpoint ACL cannot say.
    client_keys: bool = False
    members: tuple[Acl, ...] = ()

    ALLOW_ALL: ClassVar[Acl]
    DENY_ALL: ClassVar[Acl]
    AUTHENTICATED: ClassVar[Acl]
    CLIENT_KEYS: ClassVar[Acl]

    @staticmethod
    def allow_callers(*matchers: CallerMatcher) -> Acl:
        if not matchers:
            raise ValueError("Acl.allow_callers needs at least one caller")
        return Acl(discovery_pb2.Endpoint.CALLERS, tuple(matchers))

    @staticmethod
    def any_of(*acls: Acl) -> Acl:
        """Admits whoever any of ``acls`` admits: ``Acl.any_of(Acl.CLIENT_KEYS, Acl.AUTHENTICATED)``.
        For an MCP endpoint and its tools."""
        if len(acls) < 2:
            raise ValueError("Acl.any_of needs at least two ACLs")
        flat: list[Acl] = []
        for a in acls:
            flat.extend(a.members if a.members else (a,))
        return Acl(discovery_pb2.Endpoint.DENY_ALL, members=tuple(flat))

    @property
    def mcp_only(self) -> bool:
        """Whether only an MCP endpoint can state this ACL."""
        return self.client_keys or bool(self.members)

    def to_mcp_pb(self) -> discovery_pb2.McpAcl:
        """The ACL as an MCP endpoint or tool declares it."""
        pb = discovery_pb2.McpAcl()
        for member in self.members or (self,):
            if member.client_keys:
                pb.client_keys = True
            elif member.kind == discovery_pb2.Endpoint.ALLOW_ALL:
                pb.allow_all = True
            elif member.kind == discovery_pb2.Endpoint.DENY_ALL:
                pb.deny_all = True
            elif member.kind == discovery_pb2.Endpoint.AUTHENTICATED:
                pb.tokens = True
            elif member.kind == discovery_pb2.Endpoint.CALLERS:
                pb.callers.extend(member.callers_pb())
        return pb

    @property
    def value(self) -> discovery_pb2.Endpoint.Acl:
        """The protocol's acl kind — what ``Acl`` was when it was an enum."""
        return self.kind

    def callers_pb(self) -> list[discovery_pb2.CallerMatcher]:
        return [m.to_pb() for m in self.callers]


Acl.ALLOW_ALL = Acl(discovery_pb2.Endpoint.ALLOW_ALL)
Acl.DENY_ALL = Acl(discovery_pb2.Endpoint.DENY_ALL)
Acl.AUTHENTICATED = Acl(discovery_pb2.Endpoint.AUTHENTICATED)
# Its kind is never sent: an MCP endpoint states it as `client_keys`, and an ordinary one refuses it.
Acl.CLIENT_KEYS = Acl(discovery_pb2.Endpoint.DENY_ALL, client_keys=True)


@dataclass(frozen=True)
class SseEvent:
    """A server-sent event under a name of its own, which an ``@sse`` handler may yield beside text:
    an agent turn that stops for approval ends its stream with ``SseEvent("approval", requests)``.
    ``value`` is sent as JSON; a dataclass, a list or a dict of them is encoded field by field.
    Needs protocol 1.11 of the runtime."""

    name: str
    value: Any

    def __post_init__(self) -> None:
        if not self.name or "\n" in self.name or "\r" in self.name:
            raise ValueError(f"an event name must be one non-empty line, not {self.name!r}")

    def data(self) -> str:
        import dataclasses
        import json

        def plain(v: Any) -> Any:
            if dataclasses.is_dataclass(v) and not isinstance(v, type):
                return {k: plain(x) for k, x in dataclasses.asdict(v).items()}
            if isinstance(v, (list, tuple)):
                return [plain(x) for x in v]
            if isinstance(v, dict):
                return {k: plain(x) for k, x in v.items()}
            return v

        return json.dumps(plain(self.value), separators=(",", ":"))


class HttpProblem(Exception):
    """Raise from a handler to answer with this status and message."""

    def __init__(self, status: int, message: str) -> None:
        super().__init__(message)
        self.status = status
        self.message = message


@dataclass(frozen=True)
class Respond:
    """What a route returns to choose its response's status and headers: ``return Respond.html(page)``,
    ``Respond.redirect("/account")``, or ``Respond(cart, status=201)`` around a value it could answer
    alone. Any route but a stream or a socket may return one, whatever its annotation; a route that
    returns nothing else is annotated ``-> Respond``.

    ``content_type`` is the body's, and never a header here. Left out, a value is encoded as it would
    be without this. With it, the body is text or bytes, sent as given."""

    body: Any = None
    status: int = 200
    headers: tuple[tuple[str, str], ...] = ()
    content_type: str | None = None

    def __post_init__(self) -> None:
        if not 200 <= self.status <= 599:
            raise ValueError(f"{self.status} is not a response's status")
        if self.content_type is not None and not isinstance(self.body, (str, bytes)):
            raise ValueError("a body with a content type of its own is text or bytes")
        for name, value in self.headers:
            if name.lower() == "content-type":
                raise ValueError("Content-Type is the body's: pass content_type")
            # A line break would end the header and begin another of the value's own writing.
            if any(c in "\r\n\0" for c in name + value):
                raise ValueError(f"the header '{name!r}' holds a line break")

    @staticmethod
    def html(page: str) -> Respond:
        return Respond(page, content_type="text/html; charset=utf-8")

    @staticmethod
    def data(body: bytes, content_type: str) -> Respond:
        """Bytes under a content type: a stylesheet, an image."""
        return Respond(body, content_type=content_type)

    @staticmethod
    def redirect(location: str, status: int = 303) -> Respond:
        """``303 See Other`` by default: the right answer to a form post, and safe after a ``POST``."""
        return Respond(status=status, headers=(("Location", location),))

    def header(self, name: str, value: str) -> Respond:
        """This response with one more header; the same name may be given twice, as ``Set-Cookie`` is."""
        return replace(self, headers=(*self.headers, (name, value)))

    def _encoded(self) -> tuple[str, bytes]:
        if self.body is None or isinstance(self.body, Done):
            return "", b""
        if self.content_type is not None:
            return self.content_type, self.body.encode("utf-8") if isinstance(self.body, str) else self.body
        codec = default_codec_for(type(self.body))
        with _at_edge():
            return codec.content_type, codec.encode(self.body)


class SocketClosed(Exception):
    """Raised by ``Socket.send`` once the socket is closed. A handler that lets it escape has
    ended as a handler ends when its client goes: it is not a failure."""


class Socket:
    """A socket route handler's hold on its open socket.

    ``async for text in socket`` reads frames until the socket is closed; ``await socket.send(text)``
    writes one. The sidecar holds the socket itself — its ACL, its limits, its close codes — and
    relays each frame.
    """

    def __init__(self, receive: Callable[[], Awaitable[str | None]], send: Callable[[str], Awaitable[None]]) -> None:
        self._receive = receive
        self._send = send

    def __aiter__(self) -> Socket:
        return self

    async def __anext__(self) -> str:
        text = await self.receive()
        if text is None:
            raise StopAsyncIteration
        return text

    async def receive(self) -> str | None:
        """The next frame, or ``None`` once the socket is closed."""
        return await self._receive()

    async def send(self, text: str) -> None:
        """Sends a frame; raises ``SocketClosed`` once the socket is closed."""
        await self._send(text)


_MARK = "_ankka_route"
_PLACEHOLDER = re.compile(r"\{([A-Za-z_][A-Za-z0-9_]*)\}")


def _route(
    method: str, streaming: bool = False, is_socket: bool = False
) -> Callable[..., Callable[[Callable[..., Any]], Callable[..., Any]]]:
    def with_template(
        template: str,
        *,
        acl: Acl | None = None,
        only_reads: bool | None = None,
        refuses_acting: bool | None = None,
        changes_for_person: bool | None = None,
    ) -> Callable[[Callable[..., Any]], Callable[..., Any]]:
        """``acl`` replaces the endpoint's for this route alone; omitted, the endpoint's applies.

        ``only_reads`` says the route changes nothing, whatever its method, so a service acting for a
        person under a read-only leave may call it, as it may any GET. ``refuses_acting`` says the
        route admits no service acting for a person. Each replaces the endpoint's for this route
        alone, and needs protocol 1.25 of the runtime.

        ``changes_for_person`` says a service acting for a person may use the route to change
        something for them, under a leave that allows changes and names this service. It replaces the
        endpoint's too, needs protocol 1.26, goes with neither of the other two, and is refused on a
        socket route, which no leave opens."""

        def decorate(fn: Callable[..., Any]) -> Callable[..., Any]:
            setattr(fn, _MARK, (method, template, streaming, acl, is_socket, only_reads, refuses_acting, changes_for_person))
            return fn

        return decorate

    return with_template


get = _route("GET")
post = _route("POST")
put = _route("PUT")
delete = _route("DELETE")
patch = _route("PATCH")
sse = _route("GET", streaming=True)
socket = _route("GET", is_socket=True)
"""A socket route: the handler takes the path parameters and a parameter annotated ``Socket``, and
runs for as long as the socket is open. Needs protocol 1.9 of the runtime."""


def _parse_path(value: str, tp: Any) -> Any:
    if tp is str or tp is Any:
        return value
    if tp is int:
        return int(value)
    if tp is float:
        return float(value)
    if tp is bool:
        return value == "true"
    raise HttpProblem(400, f"cannot bind a path parameter of type {tp}")


@dataclass(frozen=True)
class RouteSpec:
    id: str
    method: str
    template: str
    streaming: bool
    method_name: str
    path_params: tuple[tuple[str, Any], ...]  # (name, type) in template order
    body_param: str | None
    body_codec: Codec[Any] | None
    reply_codec: Codec[Any] | None  # None for streaming and socket routes
    acl: Acl | None = None  # None: the endpoint's
    socket: bool = False
    socket_param: str | None = None  # the parameter annotated Socket
    only_reads: bool | None = None  # None: the endpoint's
    refuses_acting: bool | None = None  # None: the endpoint's
    changes_for_person: bool | None = None  # None: the endpoint's

    @property
    def has_body(self) -> bool:
        return self.body_param is not None

    def to_pb(self) -> discovery_pb2.Route:
        route = discovery_pb2.Route(
            id=self.id,
            method=self.method,
            template=self.template,
            has_body=self.has_body,
            streaming=self.streaming,
            socket=self.socket,
        )
        # Left unset when the route declares nothing, so the sidecar reads "the endpoint's"
        # rather than ALLOW_ALL — the field is `optional` in the protocol for exactly this.
        if self.acl is not None:
            route.acl = self.acl.kind
            route.allow_callers.extend(self.acl.callers_pb())
        # The same of the marks: unset is "the endpoint's", and false is an answer of its own.
        if self.only_reads is not None:
            route.only_reads = self.only_reads
        if self.refuses_acting is not None:
            route.refuses_acting = self.refuses_acting
        if self.changes_for_person is not None:
            route.changes_for_person = self.changes_for_person
        return route


def collect_routes(cls: type) -> dict[str, RouteSpec]:
    found: dict[str, RouteSpec] = {}
    for attr, member in inspect.getmembers(cls, predicate=inspect.isfunction):
        mark = getattr(member, _MARK, None)
        if mark is None:
            continue
        method, template, streaming, route_acl, is_socket, only_reads, refuses_acting, changes_for_person = mark
        if not template.startswith("/"):
            raise RegistrationError(f"{cls.__name__}.{attr}: template '{template}' must start with '/'")
        names = _PLACEHOLDER.findall(template)
        hints = get_type_hints(member)
        params = [p for p in inspect.signature(member).parameters.values() if p.name != "self"]
        by_name = {p.name: p for p in params}
        for n in names:
            if n not in by_name:
                raise RegistrationError(f"{cls.__name__}.{attr}: template names '{{{n}}}' but the handler has no parameter '{n}'")
        extra = [p.name for p in params if p.name not in names]
        socket_param: str | None = None
        if is_socket and changes_for_person:
            raise RegistrationError(
                f"{cls.__name__}.{attr}: a socket route cannot be marked as changing for a person; no leave opens a socket"
            )
        if is_socket:
            sockets = [n for n in extra if hints.get(n) is Socket]
            if len(sockets) != 1:
                raise RegistrationError(
                    f"{cls.__name__}.{attr}: a socket route's handler takes one parameter annotated Socket"
                )
            socket_param = sockets[0]
            others = [n for n in extra if n != socket_param]
            if others:
                raise RegistrationError(f"{cls.__name__}.{attr}: a socket route takes no body, found {others}")
            extra = []
        if len(extra) > 1:
            raise RegistrationError(f"{cls.__name__}.{attr}: at most one parameter may be the body, found {extra}")
        body_param = extra[0] if extra else None
        if body_param is not None and method == "GET":
            raise RegistrationError(f"{cls.__name__}.{attr}: a GET route cannot take a body parameter ('{body_param}')")
        ret = hints.get("return")
        found[attr] = RouteSpec(
            id=attr,
            method=method,
            template=template,
            streaming=streaming,
            method_name=attr,
            path_params=tuple((n, hints.get(n, str)) for n in names),
            body_param=body_param,
            body_codec=default_codec_for(hints[body_param]) if body_param else None,
            reply_codec=None if (streaming or is_socket) else default_codec_for(Done if ret is None or ret is Respond else ret),
            acl=route_acl,
            socket=is_socket,
            socket_param=socket_param,
            only_reads=only_reads,
            refuses_acting=refuses_acting,
            changes_for_person=changes_for_person,
        )
    return found


def _contradiction(cls: type[Endpoint], spec: RouteSpec) -> str | None:
    """What is wrong with a route's marks together, each the endpoint's where the route says nothing."""

    def effective(own: bool | None, whole: bool) -> bool:
        return whole if own is None else own

    if spec.socket or not effective(spec.changes_for_person, cls.changes_for_person):
        return None
    route = f"{spec.method} {cls.prefix}{spec.template}"
    if effective(spec.only_reads, cls.only_reads):
        return f"{route} is marked as only reading and as changing for a person; it can be one or the other"
    if effective(spec.refuses_acting, cls.refuses_acting):
        return f"{route} is marked as changing for a person and refuses acting services; it can be one or the other"
    return None


_current: ContextVar[RequestContext | None] = ContextVar("ankka_request", default=None)


class Endpoint(HasSecrets, HasStorage, HasServices, HasErasures, HasClientKeys):
    """Subclass this. Class attributes: ``prefix`` and ``acl``, and optionally ``only_reads``,
    ``refuses_acting`` and ``changes_for_person``, which are every route's unless the route states its
    own. Routes are decorated methods."""

    prefix: ClassVar[str]
    acl: ClassVar[Acl]
    only_reads: ClassVar[bool] = False
    refuses_acting: ClassVar[bool] = False
    changes_for_person: ClassVar[bool] = False
    _routes: ClassVar[dict[str, RouteSpec]]

    def __init_subclass__(cls, **kwargs: Any) -> None:
        super().__init_subclass__(**kwargs)
        if not hasattr(cls, "prefix"):
            raise RegistrationError(f"{cls.__name__} must declare a prefix")
        if not cls.prefix.startswith("/"):
            raise RegistrationError(f"{cls.__name__}: prefix '{cls.prefix}' must start with '/'")
        # Required, not defaulted, and checked here so it fails when the class is defined rather
        # than on the first request: the Scala SDK makes `acl` abstract for the same reason, that
        # an unstated acl is a decision nobody made. A default of ALLOW_ALL would open an endpoint
        # to the internet because its author did not think about it.
        if not hasattr(cls, "acl"):
            raise RegistrationError(
                f"{cls.__name__} must declare an acl — say 'acl = Acl.ALLOW_ALL' for a public "
                "endpoint, or Acl.AUTHENTICATED, Acl.DENY_ALL or Acl.allow_callers(...)"
            )
        cls._routes = collect_routes(cls)
        for spec in cls._routes.values():
            contradiction = _contradiction(cls, spec)
            if contradiction is not None:
                raise RegistrationError(f"{cls.__name__}: {contradiction}")
        owned = [cls.acl] + [r.acl for r in cls._routes.values() if r.acl is not None]
        if any(a.mcp_only for a in owned):
            raise RegistrationError(
                f"{cls.__name__}: Acl.CLIENT_KEYS and Acl.any_of are for an McpEndpoint and its tools; "
                "an endpoint states Acl.ALLOW_ALL, Acl.DENY_ALL, Acl.AUTHENTICATED or Acl.allow_callers(...)"
            )

    @property
    def request(self) -> RequestContext:
        ctx = _current.get()
        if ctx is None:
            raise RuntimeError("request is only available inside a route handler")
        return ctx

    @classmethod
    def endpoint_id(cls) -> str:
        return cls.__name__

    @classmethod
    def routes(cls) -> dict[str, RouteSpec]:
        return cls._routes

    @classmethod
    def to_endpoint(cls) -> discovery_pb2.Endpoint:
        return discovery_pb2.Endpoint(
            id=cls.endpoint_id(),
            prefix=cls.prefix,
            acl=cls.acl.kind,
            routes=[r.to_pb() for r in sorted(cls._routes.values(), key=lambda r: r.id)],
            allow_callers=cls.acl.callers_pb(),
            only_reads=cls.only_reads,
            refuses_acting=cls.refuses_acting,
            changes_for_person=cls.changes_for_person,
        )

    async def _handle(self, spec: RouteSpec, path_args: list[str], body: bytes, ctx: RequestContext) -> tuple[int, str, bytes, tuple[tuple[str, str], ...]]:
        """Runs a plain route: (status, content type, body, headers)."""
        token = _current.set(ctx)
        try:
            kwargs = self._bind(spec, path_args, body)
            result = getattr(self, spec.method_name)(**kwargs)
            if isinstance(result, Awaitable):
                result = await result
            if isinstance(result, Respond):
                content_type, encoded = result._encoded()
                return result.status, content_type, encoded, result.headers
            codec = spec.reply_codec
            assert codec is not None
            if result is None or isinstance(result, Done):
                return 204, codec.content_type, b"", ()  # as a Scala endpoint answers Done: no content
            with _at_edge():  # a reply is the edge: a personal field is its value beside its subject
                return 200, codec.content_type, codec.encode(result), ()
        finally:
            _current.reset(token)

    async def _handle_stream(self, spec: RouteSpec, path_args: list[str], body: bytes, ctx: RequestContext) -> AsyncIterator[str]:
        token = _current.set(ctx)
        try:
            kwargs = self._bind(spec, path_args, body)
            result = getattr(self, spec.method_name)(**kwargs)
            if isinstance(result, Awaitable):
                result = await result
            async for frame in typing.cast(AsyncIterator[str], result):
                yield frame
        finally:
            _current.reset(token)

    async def _handle_socket(self, spec: RouteSpec, path_args: list[str], socket: Socket, ctx: RequestContext) -> None:
        """Runs a socket route's handler for as long as it lasts, with the opening request as its
        ``request`` throughout."""
        token = _current.set(ctx)
        try:
            kwargs = self._bind(spec, path_args, b"")
            assert spec.socket_param is not None
            kwargs[spec.socket_param] = socket
            await getattr(self, spec.method_name)(**kwargs)
        finally:
            _current.reset(token)

    def _bind(self, spec: RouteSpec, path_args: list[str], body: bytes) -> dict[str, Any]:
        kwargs: dict[str, Any] = {}
        for (name, tp), raw in zip(spec.path_params, path_args, strict=True):
            kwargs[name] = _parse_path(raw, tp)
        if spec.body_param is not None:
            assert spec.body_codec is not None
            try:
                with _at_edge():
                    kwargs[spec.body_param] = spec.body_codec.decode(body)
            except Exception as e:  # a body that does not decode is the caller's problem
                raise HttpProblem(400, f"cannot decode the request body: {e}") from e
        return kwargs


def _at_edge() -> Any:
    """``personal.at_edge``; imported here because ``personal`` imports the client, which imports this."""
    from ankka.personal import at_edge

    return at_edge()
