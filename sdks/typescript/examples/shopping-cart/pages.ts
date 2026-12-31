// A website's routes: a page with a cookie, a redirect and a stylesheet.
import { Acl, Done, Endpoint, Respond, get, post } from "ankka"

export const PAGE = "<!doctype html><title>Account</title>"
export const STYLESHEET = new TextEncoder().encode("body { margin: 0 }")

// docs:start pages
export class SiteEndpoint extends Endpoint {
  static readonly prefix = "/site"
  static readonly acl = Acl.allowAll
  static readonly routes = {
    account: get("/account", Done, () => Respond.html(PAGE).header("Set-Cookie", "session=s-1; HttpOnly")),
    logout: post("/logout", Done, () => Respond.redirect("/")), // 303 See Other, Location: /
    stylesheet: get("/style.css", Done, () => Respond.bytes("text/css", STYLESHEET)),
  }
}
// docs:end pages
