"""The documentation's HTTP samples (docs/build/http-endpoints.md), run against the endpoint
test kit: query parameters, headers, a streaming route reading its query, the principal a verified
token names, and a route whose ACL differs from its endpoint's."""

from __future__ import annotations

import asyncio

import pytest

from ankka import Acl, Ankka, Endpoint, Principal, Respond, get
from ankka._proto.ankka.protocol.v1 import discovery_pb2, endpoint_pb2
from ankka.server import HttpServicer
from ankka.testkit import EndpointTestKit
from tests.query_endpoint import PAGE, STYLESHEET, AccountEndpoint, MixedAclEndpoint, QueryEndpoint, SearchResult, SiteEndpoint


def test_query_parameters_are_read_from_the_request() -> None:
    kit = EndpointTestKit.of(QueryEndpoint)
    full = kit.get("/search/", query=[("q", "pens"), ("limit", "5"), ("tag", "a"), ("tag", "b"), ("verbose", "")])
    assert full.json() == {"term": "pens", "limit": 5, "tags": ["a", "b"], "verbose": True}
    assert kit.get("/search/", query=[("q", "ink")]).json() == {"term": "ink", "limit": 20, "tags": [], "verbose": False}
    missing = kit.get("/search/")
    assert missing.status == 400 and "q" in missing.text()
    assert SearchResult("pens", 5, ["a", "b"], True).term == "pens"


def test_a_header_is_read_by_name_whatever_its_case() -> None:
    kit = EndpointTestKit.of(QueryEndpoint)
    assert kit.get("/search/trace").text() == "none"
    assert kit.get("/search/trace", headers=[("x-trace-id", "t-1")]).text() == "t-1"


def test_a_streaming_route_reads_its_query_before_streaming() -> None:
    kit = EndpointTestKit.of(QueryEndpoint)
    assert kit.get("/search/stream", query=[("q", "pen"), ("count", "3")]).text().split("\n") == ["pen-1", "pen-2", "pen-3"]


def test_the_handler_reads_the_principal_the_token_named() -> None:
    ada = Principal("ada", roles=frozenset({"admin", "support"}), claims={"tier": "gold"}, issuer="corp")
    kit = EndpointTestKit.of(AccountEndpoint)
    assert kit.get("/account/me", principal=ada).text() == "ada from corp roles=admin,support tier=gold"
    assert AccountEndpoint.to_endpoint().acl == discovery_pb2.Endpoint.AUTHENTICATED


def test_a_routes_own_acl_replaces_the_endpoints_for_that_route() -> None:
    routes = {r.id: r for r in MixedAclEndpoint.to_endpoint().routes}
    assert MixedAclEndpoint.to_endpoint().acl == discovery_pb2.Endpoint.ALLOW_ALL
    assert not routes["cart"].HasField("acl") and routes["purge"].acl == discovery_pb2.Endpoint.AUTHENTICATED
    kit = EndpointTestKit.of(MixedAclEndpoint)
    assert kit.get("/mixed/c1").text() == "cart:c1"
    assert kit.delete("/mixed/c1", principal=Principal("sam")).text() == "purged:c1 by sam"


def test_a_route_answers_a_page_with_a_cookie_a_redirect_and_bytes() -> None:
    kit = EndpointTestKit.of(SiteEndpoint)
    page = kit.get("/site/account")
    assert (page.status, page.content_type, page.text()) == (200, "text/html; charset=utf-8", PAGE)
    assert page.header("set-cookie") == "session=s-1; HttpOnly"
    out = kit.request("POST", "/site/logout")
    assert (out.status, out.header("Location"), out.body) == (303, "/", b"")
    css = kit.get("/site/style.css")
    assert (css.content_type, css.body, css.headers) == ("text/css", STYLESHEET, ())


def test_a_value_may_be_answered_with_a_status_whatever_the_route_is_annotated() -> None:
    class Made(Endpoint):
        prefix = "/made"
        acl = Acl.ALLOW_ALL

        @get("/{name}")
        def one(self, name: str) -> SearchResult | Respond:
            found = SearchResult(name, 1, [], False)
            return Respond(found, status=201) if name == "new" else found

    kit = EndpointTestKit.of(Made)
    assert (kit.get("/made/new").status, kit.get("/made/old").status) == (201, 200)
    assert kit.get("/made/new").json()["term"] == "new"
    assert kit.get("/made/new").content_type == kit.get("/made/old").content_type


def test_a_response_that_could_not_be_sent_as_written_is_refused() -> None:
    for refused in (
        lambda: Respond().header("X-Name", "a\r\nSet-Cookie: b=c"),
        lambda: Respond().header("Content-Type", "text/html"),
        lambda: Respond(status=99),
        lambda: Respond(SearchResult("a", 1, [], False), content_type="text/html"),
    ):
        with pytest.raises(ValueError):
            refused()


def test_the_server_sends_a_responses_status_and_headers_to_the_runtime() -> None:
    servicer = HttpServicer(Ankka.service().register(SiteEndpoint)._registry, None)  # type: ignore[arg-type]

    def sent(route: str) -> endpoint_pb2.HttpResponse:
        request = endpoint_pb2.HttpRequest(endpoint_id=SiteEndpoint.endpoint_id(), route_id=route)
        return asyncio.run(servicer.Handle(request, None)).response

    page = sent("account")
    assert (page.status, page.content_type, page.body.decode()) == (200, "text/html; charset=utf-8", PAGE)
    assert [(h.name, h.value) for h in page.headers] == [("Set-Cookie", "session=s-1; HttpOnly")]
    out = sent("logout")
    assert (out.status, [(h.name, h.value) for h in out.headers]) == (303, [("Location", "/")])
