import assert from "node:assert/strict"
import { test } from "node:test"
import { Acl, Endpoint, Respond, get, s, type Infer } from "ankka"
import { EndpointTestKit } from "ankka/testkit"
import { PAGE, STYLESHEET, SiteEndpoint } from "./pages.ts"

test("a route answers a page with a cookie, a redirect and bytes", async () => {
  const kit = EndpointTestKit.of(SiteEndpoint)
  const page = await kit.request("GET", "/site/account")
  assert.deepEqual([page.status, page.contentType, page.text()], [200, "text/html; charset=utf-8", PAGE])
  assert.equal(page.header("set-cookie"), "session=s-1; HttpOnly")
  const out = await kit.request("POST", "/site/logout")
  assert.deepEqual([out.status, out.header("Location"), out.body.length], [303, "/", 0])
  const css = await kit.request("GET", "/site/style.css")
  assert.deepEqual([css.contentType, css.body, css.headers], ["text/css", STYLESHEET, []])
})

const Item = s.record("Item", { name: s.string })

test("a value may be answered with a status, encoded by the route's reply shape", async () => {
  class Items extends Endpoint {
    static readonly prefix = "/items"
    static readonly acl = Acl.allowAll
    static readonly routes = {
      one: get("/{name}", Item, (_: Items, req) => {
        const item: Infer<typeof Item> = { name: req.params.name }
        return item.name === "new" ? Respond.of(item, { status: 201 }) : item
      }),
    }
  }
  const kit = EndpointTestKit.of(Items)
  const made = await kit.request("GET", "/items/new")
  const old = await kit.request("GET", "/items/old")
  assert.deepEqual([made.status, made.json(), made.contentType], [201, { name: "new" }, old.contentType])
  assert.equal(old.status, 200)
})

test("a response that could not be sent as written is refused", () => {
  assert.throws(() => Respond.html("").header("X-Name", "a\r\nSet-Cookie: b=c"), /line break/)
  assert.throws(() => Respond.html("").header("content-type", "text/css"), /Content-Type/)
  assert.throws(() => Respond.html("").withStatus(99), RangeError)
})
