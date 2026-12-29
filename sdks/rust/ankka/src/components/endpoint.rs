//! HTTP endpoints: routes declared here and served by the runtime. The runtime's router matches a
//! request to a declared route, applies the ACL and forwards it; the service only runs the handler.
//!
//! ```ignore
//! pub struct CartApi;
//!
//! impl Endpoint for CartApi {
//!     const ENDPOINT_ID: &'static str = "CartApi";
//!     const PREFIX: &'static str = "/carts";
//!
//!     fn acl() -> Acl { Acl::AllowAll }
//!
//!     fn routes() -> Routes<Self> {
//!         Routes::new()
//!             .get("/{cartId}", get_cart)
//!             .post("/{cartId}/items", add_item)          // async fn(&Request, LineItem) -> …
//!             .delete("/{cartId}/items/{productId}", remove_item)
//!     }
//! }
//! ```
//!
//! A handler is an `async fn` that answers `Result<R, HttpProblem>`, where `R` is a [`Response`] or any value its
//! default codec encodes. A `post`, `put` or `patch` handler takes the request's body, decoded
//! as its second parameter's type; `()` there means the route takes no body. These routes
//! answer whole. Others stream, or open a socket:
//! `Routes::stream`, `Routes::sse` and `Routes::socket`.

use std::marker::PhantomData;
use std::rc::Rc;

use serde::de::DeserializeOwned;

use super::Running;
use crate::client::Client;
use crate::codec::Auto;
use crate::context::{Context, Metadata};
use crate::effects::http::{HttpProblem, IntoResponse, Response};
use crate::proto;
use crate::services::ServiceRef;

/// An HTTP endpoint. Implement it on a unit struct and hand the value to
/// [`Service::endpoint`](crate::Service::endpoint).
pub trait Endpoint: Sized + 'static {
    /// The endpoint's id: what log lines and the console name it by, unique within the service.
    const ENDPOINT_ID: &'static str;

    /// The path every route is under, starting with `/`: `"/carts"`.
    const PREFIX: &'static str;

    /// Who may call it. Required, not defaulted: an endpoint open to the internet because nobody
    /// said otherwise is a decision nobody made.
    fn acl() -> Acl;

    /// The routes, relative to [`PREFIX`](Endpoint::PREFIX).
    fn routes() -> Routes<Self>;

    /// Whether every route only reads, whatever its method, so that a read-only leave opens it. Say
    /// it of one route with [`Routes::only_reads`]. Needs a runtime at protocol 1.25.
    fn only_reads() -> bool {
        false
    }

    /// Whether every route refuses a service acting for a person, and so admits a person only by
    /// their own token. Say it of one route with [`Routes::refusing_acting`]. Needs a runtime at
    /// protocol 1.25.
    fn refuses_acting() -> bool {
        false
    }

    /// Whether every route may be used to change something for a person, so that a leave that allows
    /// changes and names this service opens it. A socket takes no such mark: no leave opens one. Say
    /// it of one route with [`Routes::changing_for_person`]. Needs a runtime at protocol 1.26.
    fn changes_for_person() -> bool {
        false
    }
}

/// Who may call an endpoint or a route. In a cluster the caller is read from the certificate the
/// platform issued the calling workload, never from the request; outside one every caller is the
/// local machine, which `Callers` admits.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Acl {
    /// Anyone.
    AllowAll,
    /// No one.
    DenyAll,
    /// A caller with a verified token; the route sees its [`Principal`].
    Authenticated,
    /// Only the callers named.
    Callers(Vec<CallerMatcher>),
    /// A caller holding a client key the service issued (protocol 1.20). Only an
    /// [`McpEndpoint`](super::McpEndpoint) or one of its tools takes it.
    ClientKeys,
    /// A caller any one of these admits (protocol 1.20). Only an
    /// [`McpEndpoint`](super::McpEndpoint) or one of its tools takes it.
    AnyOf(Vec<Acl>),
}

impl Acl {
    fn kind(&self) -> proto::endpoint::Acl {
        match self {
            Acl::AllowAll => proto::endpoint::Acl::AllowAll,
            Acl::DenyAll => proto::endpoint::Acl::DenyAll,
            Acl::Authenticated => proto::endpoint::Acl::Authenticated,
            Acl::Callers(_) => proto::endpoint::Acl::Callers,
            // Refused by `problems` on an HTTP endpoint; nobody, should it be served regardless.
            Acl::ClientKeys | Acl::AnyOf(_) => proto::endpoint::Acl::DenyAll,
        }
    }

    /// Whether this is, or contains, an ACL only an MCP endpoint takes.
    pub(crate) fn is_mcp_only(&self) -> bool {
        matches!(self, Acl::ClientKeys | Acl::AnyOf(_))
    }

    /// The ACL as an MCP endpoint's discovery carries it: one message whose flags admit whoever
    /// any of them admits, so `AnyOf` is its members' flags together.
    pub(crate) fn to_mcp(&self) -> proto::McpAcl {
        let mut acl = proto::McpAcl::default();
        self.fold_into(&mut acl);
        acl
    }

    fn fold_into(&self, acl: &mut proto::McpAcl) {
        match self {
            Acl::AllowAll => acl.allow_all = true,
            Acl::DenyAll => acl.deny_all = true,
            Acl::Authenticated => acl.tokens = true,
            Acl::ClientKeys => acl.client_keys = true,
            Acl::Callers(matchers) => acl
                .callers
                .extend(matchers.iter().map(CallerMatcher::to_proto)),
            Acl::AnyOf(members) => members.iter().for_each(|m| m.fold_into(acl)),
        }
    }

    /// What is wrong with this ACL on an MCP endpoint or tool named `owner`, if anything.
    pub(crate) fn mcp_problems(&self, owner: &str) -> Vec<String> {
        let mut problems = Vec::new();
        match self {
            Acl::Callers(matchers) if matchers.is_empty() => problems.push(format!(
                "{owner}: an acl of named callers must name at least one"
            )),
            Acl::AnyOf(members) if members.is_empty() => problems.push(format!(
                "{owner}: an acl of any of several must name at least one"
            )),
            Acl::AnyOf(members) => {
                if members
                    .iter()
                    .any(|m| matches!(m, Acl::AllowAll | Acl::DenyAll))
                {
                    problems.push(format!(
                        "{owner}: allow-all and deny-all cannot be one of several acls"
                    ));
                }
                for member in members {
                    problems.extend(member.mcp_problems(owner));
                }
            }
            _ => {}
        }
        problems
    }

    fn callers(&self) -> Vec<proto::CallerMatcher> {
        match self {
            Acl::Callers(matchers) => matchers.iter().map(CallerMatcher::to_proto).collect(),
            _ => Vec::new(),
        }
    }
}

/// One kind of caller an [`Acl::Callers`] admits.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum CallerMatcher {
    /// Requests from the internet, through the installation's gateway.
    Internet,
    /// A named service — in this service's project unless `project` names another.
    Service {
        /// The service's name.
        name: String,
        /// Its project; `None` for this service's own.
        project: Option<String>,
    },
    /// Any service in this service's project.
    AnyInProject,
    /// This service itself.
    SelfService,
    /// Whoever this service's project has granted the route to: a service of another project, or
    /// a registered machine (protocol 1.15). A route that does not name this can never be granted.
    Granted,
}

impl CallerMatcher {
    /// A named service in this service's own project.
    pub fn service(name: impl Into<String>) -> CallerMatcher {
        CallerMatcher::Service {
            name: name.into(),
            project: None,
        }
    }

    fn to_proto(&self) -> proto::CallerMatcher {
        use proto::caller_matcher::Kind;
        let kind = match self {
            CallerMatcher::Internet => Kind::Internet(proto::Empty {}),
            CallerMatcher::AnyInProject => Kind::AnyInProject(proto::Empty {}),
            CallerMatcher::SelfService => Kind::Self_(proto::Empty {}),
            CallerMatcher::Granted => Kind::Granted(proto::Empty {}),
            CallerMatcher::Service { name, project } => Kind::Service(proto::NamedService {
                project: project.clone(),
                name: name.clone(),
            }),
        };
        proto::CallerMatcher { kind: Some(kind) }
    }
}

/// The verified identity a request carried, on a route whose ACL is [`Acl::Authenticated`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Principal {
    /// The token's subject: the one stable key for a user.
    pub subject: String,
    /// Their name, for display.
    pub name: Option<String>,
    /// Their email, for display.
    pub email: Option<String>,
    /// Whether the identity provider verified the email.
    pub email_verified: bool,
    /// Their roles.
    pub roles: Vec<String>,
    /// Every other claim of the verified token, as text.
    pub claims: std::collections::BTreeMap<String, String>,
    /// The service's own name for the issuer that verified the token, from `ANKKA_AUTH_ISSUERS`.
    pub issuer: Option<String>,
    /// The service that sent the request for this person, under a leave of theirs (protocol 1.25).
    /// `None` when the person sent it themselves, and for a machine or a client key.
    pub acting: Option<Acting>,
}

impl Principal {
    /// A principal of `subject` and nothing else: what a test starts from.
    pub fn new(subject: impl Into<String>) -> Principal {
        Principal {
            subject: subject.into(),
            name: None,
            email: None,
            email_verified: false,
            roles: Vec::new(),
            claims: Default::default(),
            issuer: None,
            acting: None,
        }
    }

    /// This principal, with `acting` sending the request for them.
    pub fn with_acting(mut self, acting: Acting) -> Principal {
        self.acting = Some(acting);
        self
    }

    /// The service that sent the request for this person; `None` when they sent it themselves.
    pub fn acting(&self) -> Option<&Acting> {
        self.acting.as_ref()
    }

    pub(crate) fn to_proto(&self) -> proto::Principal {
        proto::Principal {
            subject: self.subject.clone(),
            name: self.name.clone(),
            email: self.email.clone(),
            email_verified: self.email_verified,
            roles: self.roles.clone(),
            claims: self.claims.clone().into_iter().collect(),
            issuer: self.issuer.clone(),
            acting: self.acting.as_ref().map(|a| proto::Acting {
                project: a.project.clone(),
                service: a.service.clone(),
                leave: a.leave.clone(),
                reference: a.reference.clone(),
                allows: a.allows.clone(),
                services: a.services.iter().map(ServiceRef::to_proto).collect(),
            }),
        }
    }
}

/// A service acting for a person under a leave the person gave it (protocol 1.25).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Acting {
    /// The service's project.
    pub project: String,
    /// The service's name.
    pub service: String,
    /// The leave's id.
    pub leave: String,
    /// The service's own word for what the leave is for.
    pub reference: String,
    /// What the leave allows: `"read"`, or `"change"` at [`services`](Acting::services).
    pub allows: String,
    /// Where a leave that allows changes allows them (protocol 1.26); none under a read-only one.
    pub services: Vec<ServiceRef>,
}

impl Acting {
    /// `service` of `project` acting under a read-only leave for `reference`, whose id is
    /// `leave-<reference>`: what a test names one with.
    pub fn reading(
        project: impl Into<String>,
        service: impl Into<String>,
        reference: impl Into<String>,
    ) -> Acting {
        let reference = reference.into();
        Acting {
            project: project.into(),
            service: service.into(),
            leave: format!("leave-{reference}"),
            reference,
            allows: "read".to_string(),
            services: Vec::new(),
        }
    }

    /// `service` of `project` acting under a leave for `reference` that allows changes at
    /// `services`, whose id is `leave-<reference>`: what a test names one with.
    pub fn changing(
        project: impl Into<String>,
        service: impl Into<String>,
        reference: impl Into<String>,
        services: impl IntoIterator<Item = impl Into<ServiceRef>>,
    ) -> Acting {
        Acting {
            allows: "change".to_string(),
            services: services.into_iter().map(Into::into).collect(),
            ..Acting::reading(project, service, reference)
        }
    }

    /// Where a leave that allows changes allows them; none under a read-only one.
    pub fn services(&self) -> &[ServiceRef] {
        &self.services
    }

    /// Whether the leave lets the service change something for the person, at the services it names.
    /// A route a handler runs for has been held to that already.
    pub fn allows_changes(&self) -> bool {
        self.allows == "change"
    }

    /// Whether the leave lets the service read for the person and change nothing.
    pub fn read_only(&self) -> bool {
        self.allows == "read"
    }
}

/// Which workload sent a request, as the platform established it.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Caller {
    /// The internet, through the gateway.
    Gateway,
    /// A service of this installation.
    Service {
        /// Its project.
        project: String,
        /// Its name.
        name: String,
    },
    /// A machine registered on an organization, proven by a token the control plane issued
    /// (protocol 1.15). Without its token, the same request is the gateway.
    Machine {
        /// The organization it is registered on.
        organization: String,
        /// Its name.
        name: String,
    },
    /// The local machine, outside a cluster.
    Local,
}

impl Caller {
    pub(crate) fn to_proto(&self) -> proto::Caller {
        use proto::caller::Kind;
        let kind = match self {
            Caller::Gateway => Kind::Gateway(proto::Empty {}),
            Caller::Service { project, name } => Kind::Service(proto::ServiceCaller {
                project: project.clone(),
                name: name.clone(),
            }),
            Caller::Machine { organization, name } => Kind::Machine(proto::MachineCaller {
                organization: organization.clone(),
                name: name.clone(),
            }),
            Caller::Local => Kind::Local(proto::Empty {}),
        };
        proto::Caller { kind: Some(kind) }
    }
}

/// A request forwarded to a route.
#[derive(Debug, Clone)]
pub struct Request {
    names: Vec<String>,
    path_args: Vec<String>,
    query: Vec<(String, String)>,
    headers: Vec<(String, String)>,
    content_type: String,
    body: Vec<u8>,
    principal: Option<Principal>,
    caller: Caller,
    context: Context,
}

impl Request {
    /// The path parameter the route's template names `name`: `"cartId"` in `/{cartId}/items`.
    ///
    /// # Panics
    ///
    /// When the template names no such parameter, which is a mistake in the route, not the
    /// request.
    pub fn path(&self, name: &str) -> &str {
        match self.names.iter().position(|n| n == name) {
            Some(i) => self.path_args.get(i).map_or("", String::as_str),
            None => panic!("the route's template has no parameter '{name}'"),
        }
    }

    /// The path parameters, in template order.
    pub fn path_args(&self) -> &[String] {
        &self.path_args
    }

    /// The first query parameter `name`.
    pub fn query(&self, name: &str) -> Option<&str> {
        self.query
            .iter()
            .find(|(n, _)| n == name)
            .map(|(_, v)| v.as_str())
    }

    /// Every query parameter, in request order.
    pub fn query_pairs(&self) -> &[(String, String)] {
        &self.query
    }

    /// The first header `name`, matched without regard to case.
    pub fn header(&self, name: &str) -> Option<&str> {
        self.headers
            .iter()
            .find(|(n, _)| n.eq_ignore_ascii_case(name))
            .map(|(_, v)| v.as_str())
    }

    /// Every header, in request order.
    pub fn headers(&self) -> &[(String, String)] {
        &self.headers
    }

    /// The request body's content type.
    pub fn content_type(&self) -> &str {
        &self.content_type
    }

    /// The raw body.
    pub fn body(&self) -> &[u8] {
        &self.body
    }

    /// The body decoded as `T` by its default codec; one that does not decode is a `400`.
    pub fn body_as<T: DeserializeOwned + 'static>(&self) -> Result<T, HttpProblem> {
        Auto::<T>::new()
            .decode_edge(&self.body)
            .map_err(|e| HttpProblem::new(400, format!("cannot decode the request body: {e}")))
    }

    /// The verified identity, on an [`Acl::Authenticated`] route.
    pub fn principal(&self) -> Option<&Principal> {
        self.principal.as_ref()
    }

    /// Which workload sent the request.
    pub fn caller(&self) -> &Caller {
        &self.caller
    }

    /// The request's metadata: its trace, and the runtime's clock.
    pub fn metadata(&self) -> &Metadata {
        self.context.metadata()
    }

    /// The request as a handler's context: the clock, the client.
    pub fn context(&self) -> &Context {
        &self.context
    }

    /// A client for calling components, carrying this request's trace on.
    pub fn client(&self) -> Client {
        self.context.client()
    }
}

type Whole = Box<dyn for<'a> Fn(&'a Request) -> Running<'a, Result<Response, HttpProblem>>>;

/// How a route answers.
enum RouteHandler {
    Whole(Whole),
    Live(crate::live::LiveRoute),
}

struct RouteEntry {
    method: &'static str,
    template: String,
    names: Vec<String>,
    has_body: bool,
    acl: Option<Acl>,
    /// What the route says of itself; `None` is the endpoint's.
    only_reads: Option<bool>,
    refuses_acting: Option<bool>,
    changes_for_person: Option<bool>,
    handler: RouteHandler,
}

impl RouteEntry {
    fn id(&self) -> String {
        format!("{} {}", self.method, self.template)
    }

    fn streaming(&self) -> bool {
        if let RouteHandler::Live(crate::live::LiveRoute::Stream(_)) = self.handler {
            return true;
        }
        false
    }

    fn socket(&self) -> bool {
        if let RouteHandler::Live(crate::live::LiveRoute::Socket(_)) = self.handler {
            return true;
        }
        false
    }

    /// The request as this route's handler sees it.
    fn request(&self, owner: &str, request: proto::HttpRequest) -> Request {
        let pairs = |pairs: Vec<proto::http_request::Pair>| -> Vec<(String, String)> {
            pairs.into_iter().map(|p| (p.name, p.value)).collect()
        };
        let metadata = Metadata::from_proto(request.metadata.as_ref());
        Request {
            names: self.names.clone(),
            path_args: request.path_args,
            query: pairs(request.query),
            headers: pairs(request.headers),
            content_type: request.content_type,
            body: request.body,
            principal: request.principal.map(principal_of),
            caller: caller_of(request.caller),
            context: Context::new(owner, "", 0, metadata)
                .with_secrets()
                .with_client_keys()
                .with_storage()
                .with_services(),
        }
    }
}

/// An endpoint's routes.
pub struct Routes<E: Endpoint> {
    entries: Vec<RouteEntry>,
    problems: Vec<String>,
    marker: PhantomData<fn() -> E>,
}

impl<E: Endpoint> Default for Routes<E> {
    fn default() -> Routes<E> {
        Routes::new()
    }
}

impl<E: Endpoint> Routes<E> {
    /// No routes yet.
    pub fn new() -> Routes<E> {
        Routes {
            entries: Vec::new(),
            problems: Vec::new(),
            marker: PhantomData,
        }
    }

    /// `GET template`.
    pub fn get<R, F>(self, template: &str, handler: F) -> Routes<E>
    where
        R: IntoResponse,
        F: AsyncFn(&Request) -> Result<R, HttpProblem> + 'static,
    {
        self.without_body("GET", template, handler)
    }

    /// `DELETE template`.
    pub fn delete<R, F>(self, template: &str, handler: F) -> Routes<E>
    where
        R: IntoResponse,
        F: AsyncFn(&Request) -> Result<R, HttpProblem> + 'static,
    {
        self.without_body("DELETE", template, handler)
    }

    /// `POST template`, the body decoded as `B` (`()` for none).
    pub fn post<B, R, F>(self, template: &str, handler: F) -> Routes<E>
    where
        B: DeserializeOwned + 'static,
        R: IntoResponse,
        F: AsyncFn(&Request, B) -> Result<R, HttpProblem> + 'static,
    {
        self.with_body("POST", template, handler)
    }

    /// `PUT template`, the body decoded as `B` (`()` for none).
    pub fn put<B, R, F>(self, template: &str, handler: F) -> Routes<E>
    where
        B: DeserializeOwned + 'static,
        R: IntoResponse,
        F: AsyncFn(&Request, B) -> Result<R, HttpProblem> + 'static,
    {
        self.with_body("PUT", template, handler)
    }

    /// `PATCH template`, the body decoded as `B` (`()` for none).
    pub fn patch<B, R, F>(self, template: &str, handler: F) -> Routes<E>
    where
        B: DeserializeOwned + 'static,
        R: IntoResponse,
        F: AsyncFn(&Request, B) -> Result<R, HttpProblem> + 'static,
    {
        self.with_body("PATCH", template, handler)
    }

    /// Gives the route declared last its own ACL, replacing the endpoint's for it alone.
    pub fn with_acl(self, acl: Acl) -> Routes<E> {
        self.of_the_last("gives an acl", |route| route.acl = Some(acl))
    }

    /// Says that the route declared last only reads, whatever its method, so that a service with a
    /// read-only leave may ask it. A `GET` needs no mark. Needs a runtime at protocol 1.25.
    pub fn only_reads(self) -> Routes<E> {
        self.with_only_reads(true)
    }

    /// Says whether the route declared last only reads, over what [`Endpoint::only_reads`] says of
    /// them all.
    pub fn with_only_reads(self, only_reads: bool) -> Routes<E> {
        self.of_the_last("says what only reads", |route| {
            route.only_reads = Some(only_reads);
        })
    }

    /// Says that the route declared last refuses a service acting for a person: it admits the person
    /// only by their own token. Needs a runtime at protocol 1.25.
    pub fn refusing_acting(self) -> Routes<E> {
        self.with_refusing_acting(true)
    }

    /// Says whether the route declared last refuses acting services, over what
    /// [`Endpoint::refuses_acting`] says of them all.
    pub fn with_refusing_acting(self, refuses_acting: bool) -> Routes<E> {
        self.of_the_last("refuses acting services", |route| {
            route.refuses_acting = Some(refuses_acting);
        })
    }

    /// Says that the route declared last may be used to change something for a person: a service with
    /// a leave that allows changes and names this service may ask it, as the person. A route that
    /// only reads or refuses acting services takes no such mark, and neither does a socket. Needs a
    /// runtime at protocol 1.26.
    pub fn changing_for_person(self) -> Routes<E> {
        self.with_changing_for_person(true)
    }

    /// Says whether the route declared last changes for a person, over what
    /// [`Endpoint::changes_for_person`] says of them all.
    pub fn with_changing_for_person(self, changes_for_person: bool) -> Routes<E> {
        self.of_the_last("says what changes for a person", |route| {
            route.changes_for_person = Some(changes_for_person);
        })
    }

    /// Changes the route declared last; `does` is what the endpoint did, should there be none.
    fn of_the_last(mut self, does: &str, change: impl FnOnce(&mut RouteEntry)) -> Routes<E> {
        match self.entries.last_mut() {
            Some(route) => change(route),
            None => self.problems.push(format!(
                "endpoint '{}' {does} before declaring any route",
                E::ENDPOINT_ID
            )),
        }
        self
    }

    fn without_body<R, F>(self, method: &'static str, template: &str, handler: F) -> Routes<E>
    where
        R: IntoResponse,
        F: AsyncFn(&Request) -> Result<R, HttpProblem> + 'static,
    {
        let handler = Rc::new(handler);
        self.add(
            method,
            template,
            false,
            RouteHandler::Whole(Box::new(move |request| {
                let handler = handler.clone();
                Box::pin(async move { handler(request).await?.into_response() })
            })),
        )
    }

    fn with_body<B, R, F>(self, method: &'static str, template: &str, handler: F) -> Routes<E>
    where
        B: DeserializeOwned + 'static,
        R: IntoResponse,
        F: AsyncFn(&Request, B) -> Result<R, HttpProblem> + 'static,
    {
        let handler = Rc::new(handler);
        let has_body = std::any::type_name::<B>() != std::any::type_name::<()>();
        self.add(
            method,
            template,
            has_body,
            RouteHandler::Whole(Box::new(move |request| {
                let handler = handler.clone();
                Box::pin(async move {
                    let body: B = request.body_as()?;
                    handler(request, body).await?.into_response()
                })
            })),
        )
    }

    /// A `GET` route a process alone can answer.
    pub(crate) fn live(self, template: &str, route: crate::live::LiveRoute) -> Routes<E> {
        self.add("GET", template, false, RouteHandler::Live(route))
    }

    fn add(
        mut self,
        method: &'static str,
        template: &str,
        has_body: bool,
        handler: RouteHandler,
    ) -> Routes<E> {
        let owner = E::ENDPOINT_ID;
        if !template.starts_with('/') {
            self.problems.push(format!(
                "endpoint '{owner}': template '{template}' must start with '/'"
            ));
        }
        let names = match placeholders(template) {
            Ok(names) => names,
            Err(problem) => {
                self.problems.push(format!("endpoint '{owner}': {problem}"));
                Vec::new()
            }
        };
        if self
            .entries
            .iter()
            .any(|e| e.method == method && e.template == template)
        {
            self.problems.push(format!(
                "endpoint '{owner}' declares {method} {template} twice"
            ));
            return self;
        }
        self.entries.push(RouteEntry {
            method,
            template: template.to_string(),
            names,
            has_body,
            acl: None,
            only_reads: None,
            refuses_acting: None,
            changes_for_person: None,
            handler,
        });
        self
    }
}

/// The parameter names a template declares, in order, or why it declares none.
pub(crate) fn template_names(template: &str) -> Result<Vec<String>, String> {
    placeholders(template)
}

/// The parameter names a template declares, in order: `/{cartId}/items/{productId}`.
fn placeholders(template: &str) -> Result<Vec<String>, String> {
    let mut names = Vec::new();
    let mut rest = template;
    while let Some(open) = rest.find('{') {
        let after = &rest[open + 1..];
        let Some(close) = after.find('}') else {
            return Err(format!("template '{template}' has unbalanced braces"));
        };
        let name = &after[..close];
        let valid = name
            .chars()
            .next()
            .is_some_and(|c| c.is_ascii_alphabetic() || c == '_')
            && name.chars().all(|c| c.is_ascii_alphanumeric() || c == '_');
        if !valid {
            return Err(format!(
                "template '{template}' has a parameter named '{name}', which is not a name"
            ));
        }
        names.push(name.to_string());
        rest = &after[close + 1..];
    }
    if rest.contains('}') {
        return Err(format!("template '{template}' has unbalanced braces"));
    }
    Ok(names)
}

/// An endpoint as the service's registry holds it. Not implemented by services.
#[doc(hidden)]
pub trait RegisteredEndpoint {
    /// The endpoint's id.
    fn id(&self) -> &str;

    /// Its prefix.
    fn prefix(&self) -> &str;

    /// The endpoint as discovery describes it.
    fn to_endpoint(&self) -> proto::Endpoint;

    /// What is wrong with the declaration, all at once.
    fn problems(&self) -> Vec<String>;

    /// Runs the route a request was matched to.
    fn handle(&self, request: proto::HttpRequest) -> Running<'_, proto::HttpReply>;

    /// The route a request was matched to and the request it is given, when it answers as a stream
    /// or a socket.
    fn live(&self, request: proto::HttpRequest) -> Option<(&crate::live::LiveRoute, Request)>;
}

pub(crate) struct EndpointRegistration<E: Endpoint> {
    routes: Routes<E>,
}

impl<E: Endpoint> EndpointRegistration<E> {
    pub(crate) fn new() -> EndpointRegistration<E> {
        EndpointRegistration {
            routes: E::routes(),
        }
    }

    /// Every route as `(method, template, id)`: what the unit testkit matches a path against.
    pub(crate) fn route_table(&self) -> Vec<(String, String, String)> {
        self.routes
            .entries
            .iter()
            .map(|r| (r.method.to_string(), r.template.clone(), r.id()))
            .collect()
    }
}

impl<E: Endpoint> RegisteredEndpoint for EndpointRegistration<E> {
    fn id(&self) -> &str {
        E::ENDPOINT_ID
    }

    fn prefix(&self) -> &str {
        E::PREFIX
    }

    fn to_endpoint(&self) -> proto::Endpoint {
        let acl = E::acl();
        let mut routes: Vec<proto::Route> = self
            .routes
            .entries
            .iter()
            .map(|r| proto::Route {
                id: r.id(),
                method: r.method.to_string(),
                template: r.template.clone(),
                has_body: r.has_body,
                streaming: r.streaming(),
                socket: r.socket(),
                // Left unset when the route says nothing, so the runtime reads "the endpoint's"
                // rather than ALLOW_ALL.
                acl: r.acl.as_ref().map(|a| a.kind() as i32),
                allow_callers: r.acl.as_ref().map(Acl::callers).unwrap_or_default(),
                only_reads: r.only_reads,
                refuses_acting: r.refuses_acting,
                changes_for_person: r.changes_for_person,
            })
            .collect();
        routes.sort_by(|a, b| a.id.cmp(&b.id));
        proto::Endpoint {
            id: E::ENDPOINT_ID.to_string(),
            prefix: E::PREFIX.to_string(),
            acl: acl.kind() as i32,
            routes,
            allow_callers: acl.callers(),
            only_reads: E::only_reads(),
            refuses_acting: E::refuses_acting(),
            changes_for_person: E::changes_for_person(),
        }
    }

    fn problems(&self) -> Vec<String> {
        let owner = E::ENDPOINT_ID;
        let mut problems = self.routes.problems.clone();
        if owner.is_empty() {
            problems.push(format!("an endpoint with prefix '{}' has no id", E::PREFIX));
        }
        if !E::PREFIX.starts_with('/') {
            problems.push(format!(
                "endpoint '{owner}': prefix '{}' must start with '/'",
                E::PREFIX
            ));
        }
        let mut acls = vec![E::acl()];
        acls.extend(self.routes.entries.iter().filter_map(|r| r.acl.clone()));
        if acls
            .iter()
            .any(|a| matches!(a, Acl::Callers(matchers) if matchers.is_empty()))
        {
            problems.push(format!(
                "endpoint '{owner}': an acl of named callers must name at least one"
            ));
        }
        if acls.iter().any(Acl::is_mcp_only) {
            problems.push(format!(
                "endpoint '{owner}': client keys and any-of are acls of an MCP endpoint, not of an \
                 HTTP endpoint"
            ));
        }
        problems.extend(self.contradictory_marks());
        problems
    }

    fn handle(&self, request: proto::HttpRequest) -> Running<'_, proto::HttpReply> {
        Box::pin(self.answer(request))
    }

    fn live(&self, request: proto::HttpRequest) -> Option<(&crate::live::LiveRoute, Request)> {
        let mut routes = self.routes.entries.iter();
        let route = routes.find(|r| r.id() == request.route_id)?;
        match &route.handler {
            RouteHandler::Live(live) => Some((live, route.request(E::ENDPOINT_ID, request))),
            RouteHandler::Whole(_) => None,
        }
    }
}

impl<E: Endpoint> EndpointRegistration<E> {
    /// Marks that cannot stand together, each the endpoint's where the route says nothing: the
    /// runtime refuses them too, in the same words. A socket is held to its own mark alone, since
    /// the endpoint's does nothing to it.
    fn contradictory_marks(&self) -> Vec<String> {
        let mut problems = Vec::new();
        for r in &self.routes.entries {
            let route = format!(
                "endpoint '{}': {} {}{}",
                E::ENDPOINT_ID,
                r.method,
                E::PREFIX,
                r.template
            );
            if r.socket() {
                if r.changes_for_person == Some(true) {
                    problems.push(format!(
                        "{route} is marked as changing for a person and opens a socket, which no \
                         leave opens"
                    ));
                }
                continue;
            }
            if !r.changes_for_person.unwrap_or_else(E::changes_for_person) {
                continue;
            }
            if r.only_reads.unwrap_or_else(E::only_reads) {
                problems.push(format!(
                    "{route} is marked as only reading and as changing for a person; it can be one \
                     or the other"
                ));
            }
            if r.refuses_acting.unwrap_or_else(E::refuses_acting) {
                problems.push(format!(
                    "{route} is marked as changing for a person and refuses acting services; it can \
                     be one or the other"
                ));
            }
        }
        problems
    }

    async fn answer(&self, request: proto::HttpRequest) -> proto::HttpReply {
        let Some(route) = self
            .routes
            .entries
            .iter()
            .find(|r| r.id() == request.route_id)
        else {
            return proto::HttpReply {
                message: Some(proto::http_reply::Message::Failure(proto::Failure {
                    command_id: 0,
                    error: Some(proto::Error {
                        message: format!("unknown route {}/{}", E::ENDPOINT_ID, request.route_id),
                        code: proto::ErrorCode::NotFound as i32,
                        ..Default::default()
                    }),
                })),
            };
        };
        let forwarded = route.request(E::ENDPOINT_ID, request);
        let answered = match &route.handler {
            RouteHandler::Whole(handler) => handler(&forwarded).await,
            RouteHandler::Live(_) => Err(HttpProblem::new(
                500,
                format!("{} does not answer whole", route.id()),
            )),
        };
        let response = answered.unwrap_or_else(|problem| Response {
            status: problem.status,
            content_type: "text/plain".to_string(),
            body: problem.message.into_bytes(),
            headers: Vec::new(),
        });
        proto::HttpReply {
            message: Some(proto::http_reply::Message::Response(proto::HttpResponse {
                status: i32::from(response.status),
                content_type: response.content_type,
                body: response.body,
                headers: response
                    .headers
                    .into_iter()
                    .map(|(name, value)| proto::http_request::Pair { name, value })
                    .collect(),
            })),
        }
    }
}

/// The principal a request carried, as a handler reads it.
pub(crate) fn principal_of(p: proto::Principal) -> Principal {
    Principal {
        subject: p.subject,
        name: p.name,
        email: p.email,
        email_verified: p.email_verified,
        roles: p.roles,
        claims: p.claims.into_iter().collect(),
        issuer: p.issuer,
        acting: p.acting.map(|a| Acting {
            project: a.project,
            service: a.service,
            leave: a.leave,
            reference: a.reference,
            allows: a.allows,
            services: a.services.into_iter().map(ServiceRef::from_proto).collect(),
        }),
    }
}

pub(crate) fn caller_of(caller: Option<proto::Caller>) -> Caller {
    use proto::caller::Kind;
    match caller.and_then(|c| c.kind) {
        Some(Kind::Gateway(_)) => Caller::Gateway,
        Some(Kind::Service(s)) => Caller::Service {
            project: s.project,
            name: s.name,
        },
        Some(Kind::Machine(m)) => Caller::Machine {
            organization: m.organization,
            name: m.name,
        },
        Some(Kind::Local(_)) | None => Caller::Local,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::Done;
    use serde::Deserialize;

    #[derive(Deserialize)]
    struct Item {
        name: String,
    }

    struct Api;

    impl Endpoint for Api {
        const ENDPOINT_ID: &'static str = "Api";
        const PREFIX: &'static str = "/things";

        fn acl() -> Acl {
            Acl::AllowAll
        }

        fn routes() -> Routes<Api> {
            Routes::new()
                .get("/{id}", async |r: &Request| {
                    Ok(format!("thing {}", r.path("id")))
                })
                .post("/{id}/items", async |r: &Request, item: Item| {
                    Ok(format!("{} gets {}", r.path("id"), item.name))
                })
                .post("/{id}/touch", async |_: &Request, (): ()| Ok(Done))
                .with_acl(Acl::Callers(vec![CallerMatcher::service("orders")]))
                .delete("/{id}", async |_: &Request| -> Result<Done, HttpProblem> {
                    Err(HttpProblem::new(409, "in use"))
                })
        }
    }

    fn call(method: &str, template: &str, args: &[&str], body: &[u8]) -> proto::HttpResponse {
        let endpoint = EndpointRegistration::<Api>::new();
        let reply = crate::host::block_on(endpoint.handle(proto::HttpRequest {
            endpoint_id: "Api".into(),
            route_id: format!("{method} {template}"),
            path_args: args.iter().map(|a| a.to_string()).collect(),
            body: body.to_vec(),
            ..Default::default()
        }));
        match reply.message {
            Some(proto::http_reply::Message::Response(r)) => r,
            other => panic!("{other:?}"),
        }
    }

    #[test]
    fn discovery_describes_the_routes_their_bodies_and_their_own_acls() {
        let endpoint = EndpointRegistration::<Api>::new().to_endpoint();
        assert_eq!(
            (endpoint.id.as_str(), endpoint.prefix.as_str()),
            ("Api", "/things")
        );
        let routes: Vec<(&str, bool, Option<i32>)> = endpoint
            .routes
            .iter()
            .map(|r| (r.id.as_str(), r.has_body, r.acl))
            .collect();
        assert_eq!(
            routes,
            vec![
                ("DELETE /{id}", false, None),
                ("GET /{id}", false, None),
                ("POST /{id}/items", true, None),
                (
                    "POST /{id}/touch",
                    false,
                    Some(proto::endpoint::Acl::Callers as i32)
                ),
            ]
        );
        assert!(endpoint.routes.iter().all(|r| !r.streaming));
    }

    #[test]
    fn granted_callers_are_declared_and_a_machine_is_read_from_the_protocol() {
        use proto::caller_matcher::Kind;
        let declared =
            Acl::Callers(vec![CallerMatcher::Internet, CallerMatcher::Granted]).callers();
        let kinds: Vec<bool> = declared
            .iter()
            .map(|m| matches!(m.kind, Some(Kind::Granted(_))))
            .collect();
        assert_eq!(kinds, vec![false, true]);
        let machine = caller_of(Some(proto::Caller {
            kind: Some(proto::caller::Kind::Machine(proto::MachineCaller {
                organization: "eitheror".to_string(),
                name: "affiliate-network".to_string(),
            })),
        }));
        assert_eq!(
            machine,
            Caller::Machine {
                organization: "eitheror".to_string(),
                name: "affiliate-network".to_string()
            }
        );
        let endpoints = vec![proto::Endpoint {
            id: "Wallets".to_string(),
            allow_callers: declared,
            ..Default::default()
        }];
        let refused = crate::service::grants_refusal(&endpoints, "1.14").unwrap_or_default();
        assert!(
            refused.contains("Wallets admit granted callers"),
            "{refused}"
        );
        assert_eq!(crate::service::grants_refusal(&endpoints, "1.15"), None);
    }

    #[test]
    fn another_projects_topic_is_named_by_its_project_and_needs_1_15() {
        use crate::components::consumer::Publication;
        use crate::components::view::Source;
        let source = Source::topic("casino.players")
            .project("spinvibe")
            .to_proto();
        assert_eq!(source.project.as_deref(), Some("spinvibe"));
        let produces = Publication::to("payments.deposits")
            .project("spinvibe")
            .to_proto();
        assert_eq!(produces.project.as_deref(), Some("spinvibe"));
        assert_eq!(Source::topic("orders").to_proto().project, None);
        let components = vec![proto::Component {
            id: "partner-relay".to_string(),
            detail: Some(proto::component::Detail::Consumer(proto::ConsumerDetail {
                source: Some(source),
                produces: Some(produces),
                ..Default::default()
            })),
            ..Default::default()
        }];
        let refused =
            crate::service::cross_project_refusal(&components, "1.14").unwrap_or_default();
        assert!(
            refused.contains("partner-relay read or publish"),
            "{refused}"
        );
        assert_eq!(
            crate::service::cross_project_refusal(&components, "1.15"),
            None
        );
    }

    struct Marked;

    impl Endpoint for Marked {
        const ENDPOINT_ID: &'static str = "Marked";
        const PREFIX: &'static str = "/marked";

        fn acl() -> Acl {
            Acl::Authenticated
        }

        fn refuses_acting() -> bool {
            true
        }

        fn routes() -> Routes<Marked> {
            Routes::new()
                .post("/search", async |_: &Request, (): ()| Ok(Done))
                .only_reads()
                .post("/report", async |_: &Request, (): ()| Ok(Done))
                .with_refusing_acting(false)
                .post("/plain", async |_: &Request, (): ()| Ok(Done))
        }
    }

    #[test]
    fn a_routes_marks_are_its_own_and_one_not_given_is_the_endpoints() {
        let endpoint = EndpointRegistration::<Marked>::new().to_endpoint();
        assert_eq!(
            (endpoint.only_reads, endpoint.refuses_acting),
            (false, true)
        );
        let marks: Vec<(&str, Option<bool>, Option<bool>)> = endpoint
            .routes
            .iter()
            .map(|r| (r.id.as_str(), r.only_reads, r.refuses_acting))
            .collect();
        assert_eq!(
            marks,
            vec![
                ("POST /plain", None, None),
                ("POST /report", None, Some(false)),
                ("POST /search", Some(true), None),
            ]
        );
        let early = Routes::<Marked>::new().refusing_acting();
        assert_eq!(
            early.problems,
            ["endpoint 'Marked' refuses acting services before declaring any route"]
        );
    }

    #[test]
    fn a_mark_is_refused_by_a_runtime_before_1_25() {
        let route = |only_reads, refuses_acting| proto::Endpoint {
            id: "Orders".to_string(),
            routes: vec![proto::Route {
                only_reads,
                refuses_acting,
                ..Default::default()
            }],
            ..Default::default()
        };
        let of_the_endpoint = |only_reads, refuses_acting| proto::Endpoint {
            id: "Orders".to_string(),
            only_reads,
            refuses_acting,
            ..Default::default()
        };
        for marked in [
            route(Some(true), None),
            route(None, Some(true)),
            of_the_endpoint(true, false),
            of_the_endpoint(false, true),
        ] {
            let marked = [marked];
            let refused = crate::service::acting_refusal(&marked, "1.24").unwrap_or_default();
            assert!(
                refused.contains("Orders mark routes")
                    && refused.contains("needs protocol 1.25")
                    && refused.contains("speaks 1.24"),
                "{refused}"
            );
            assert_eq!(crate::service::acting_refusal(&marked, "1.25"), None);
        }
        assert_eq!(
            crate::service::acting_refusal(&[route(None, None)], "1.24"),
            None
        );
    }

    struct Changing;

    impl Endpoint for Changing {
        const ENDPOINT_ID: &'static str = "Changing";
        const PREFIX: &'static str = "/changing";

        fn acl() -> Acl {
            Acl::Authenticated
        }

        fn changes_for_person() -> bool {
            true
        }

        fn routes() -> Routes<Changing> {
            Routes::new()
                .post("/place", async |_: &Request, (): ()| Ok(Done))
                .post("/settings", async |_: &Request, (): ()| Ok(Done))
                .with_changing_for_person(false)
                .post("/cancel", async |_: &Request, (): ()| Ok(Done))
                .changing_for_person()
                .socket("/live", async |_: &Request, _: crate::live::Socket| Ok(()))
        }
    }

    #[test]
    fn a_route_is_marked_as_changing_for_a_person_or_is_what_its_endpoint_is() {
        let registered = EndpointRegistration::<Changing>::new();
        // The endpoint's mark says nothing of its socket.
        assert_eq!(registered.problems(), Vec::<String>::new());
        let endpoint = registered.to_endpoint();
        assert!(endpoint.changes_for_person);
        let marks: Vec<(&str, Option<bool>)> = endpoint
            .routes
            .iter()
            .map(|r| (r.id.as_str(), r.changes_for_person))
            .collect();
        assert_eq!(
            marks,
            [
                ("GET /live", None),
                ("POST /cancel", Some(true)),
                ("POST /place", None),
                ("POST /settings", Some(false)),
            ]
        );
        assert!(
            !EndpointRegistration::<Marked>::new()
                .to_endpoint()
                .changes_for_person
        );
    }

    #[test]
    fn marks_that_cannot_stand_together_are_refused_naming_the_route_and_both() {
        struct Torn;
        impl Endpoint for Torn {
            const ENDPOINT_ID: &'static str = "Torn";
            const PREFIX: &'static str = "/torn";
            fn acl() -> Acl {
                Acl::Authenticated
            }
            fn only_reads() -> bool {
                true
            }
            fn routes() -> Routes<Torn> {
                Routes::new()
                    // The endpoint's mark against the route's own.
                    .post("/a", async |_: &Request, (): ()| Ok(Done))
                    .changing_for_person()
                    .post("/b", async |_: &Request, (): ()| Ok(Done))
                    .with_only_reads(false)
                    .refusing_acting()
                    .changing_for_person()
                    .socket("/c", async |_: &Request, _: crate::live::Socket| Ok(()))
                    .changing_for_person()
                    .post("/fine", async |_: &Request, (): ()| Ok(Done))
                    .with_only_reads(false)
                    .changing_for_person()
            }
        }
        assert_eq!(
            EndpointRegistration::<Torn>::new().problems(),
            [
                "endpoint 'Torn': POST /torn/a is marked as only reading and as changing for a \
                 person; it can be one or the other",
                "endpoint 'Torn': POST /torn/b is marked as changing for a person and refuses \
                 acting services; it can be one or the other",
                "endpoint 'Torn': GET /torn/c is marked as changing for a person and opens a \
                 socket, which no leave opens",
            ]
        );
    }

    #[test]
    fn changing_for_a_person_is_refused_by_a_runtime_before_1_26() {
        let of_a_route = proto::Endpoint {
            id: "Orders".to_string(),
            routes: vec![proto::Route {
                changes_for_person: Some(true),
                ..Default::default()
            }],
            ..Default::default()
        };
        let of_the_endpoint = proto::Endpoint {
            id: "Orders".to_string(),
            changes_for_person: true,
            ..Default::default()
        };
        for marked in [[of_a_route], [of_the_endpoint]] {
            let refused = crate::service::changing_refusal(&marked, "1.25").unwrap_or_default();
            assert!(
                refused.contains("Orders mark routes as changing for a person")
                    && refused.contains("needs protocol 1.26")
                    && refused.contains("speaks 1.25"),
                "{refused}"
            );
            assert_eq!(crate::service::changing_refusal(&marked, "1.26"), None);
            assert_eq!(crate::service::acting_refusal(&marked, "1.24"), None);
        }
        let plain = [EndpointRegistration::<Marked>::new().to_endpoint()];
        assert_eq!(crate::service::changing_refusal(&plain, "1.25"), None);

        // The service itself is refused so.
        let service = crate::Service::new("test").endpoint(Changing);
        let spoken = |version: &str| proto::SidecarInfo {
            protocol_version: version.to_string(),
            ..Default::default()
        };
        let refused = service.spec(&spoken("1.25")).unwrap_err();
        assert!(refused.contains("needs protocol 1.26"), "{refused}");
        assert!(service.spec(&spoken("1.26")).is_ok());
    }

    #[test]
    fn a_principal_is_read_with_what_the_leave_allows_and_where() {
        let acting = Acting::changing("meetings", "smith", "m-42", [("shop", "orders")]);
        let read = principal_of(Principal::new("ada").with_acting(acting).to_proto());
        let read = read.acting().expect("a service acts");
        assert_eq!(
            (
                read.allows.as_str(),
                read.allows_changes(),
                read.read_only()
            ),
            ("change", true, false)
        );
        assert_eq!(read.services(), [ServiceRef::new("shop", "orders")]);
        assert_eq!(read.leave, "leave-m-42");
        let reading = Acting::reading("meetings", "smith", "m-42");
        assert!(!reading.allows_changes() && reading.services().is_empty());
    }

    #[test]
    fn a_principal_is_read_with_the_service_acting_for_it() {
        let acting =
            Principal::new("ada").with_acting(Acting::reading("meetings", "smith", "m-42"));
        assert_eq!(principal_of(acting.to_proto()), acting);
        let read = acting.acting().expect("a service acts");
        assert_eq!(
            (read.leave.as_str(), read.read_only()),
            ("leave-m-42", true)
        );
        assert_eq!(
            principal_of(Principal::new("ada").to_proto()).acting(),
            None
        );
    }

    #[test]
    fn a_route_binds_its_path_and_body_and_answers_its_value() {
        let got = call("GET", "/{id}", &["t1"], b"");
        assert_eq!(
            (got.status, got.body.as_slice()),
            (200, b"thing t1".as_slice())
        );
        let posted = call("POST", "/{id}/items", &["t1"], br#"{"name":"pen"}"#);
        assert_eq!(posted.body, b"t1 gets pen");
        assert_eq!(call("POST", "/{id}/touch", &["t1"], b"").status, 204);
    }

    #[test]
    fn a_problem_and_a_bad_body_answer_their_status() {
        let refused = call("DELETE", "/{id}", &["t1"], b"");
        assert_eq!(
            (refused.status, refused.body.as_slice()),
            (409, b"in use".as_slice())
        );
        assert_eq!(
            call("POST", "/{id}/items", &["t1"], b"not json").status,
            400
        );
    }

    #[test]
    fn templates_and_acls_are_checked_when_registered() {
        struct Bad;
        impl Endpoint for Bad {
            const ENDPOINT_ID: &'static str = "Bad";
            const PREFIX: &'static str = "things";
            fn acl() -> Acl {
                Acl::Callers(vec![])
            }
            fn routes() -> Routes<Bad> {
                Routes::new()
                    .get("{id", async |_: &Request| Ok(Done))
                    .get("/a", async |_: &Request| Ok(Done))
                    .get("/a", async |_: &Request| Ok(Done))
            }
        }
        let problems = EndpointRegistration::<Bad>::new().problems();
        for expected in [
            "must start with '/'",
            "unbalanced braces",
            "GET /a twice",
            "prefix 'things'",
            "at least one",
        ] {
            assert!(
                problems.iter().any(|p| p.contains(expected)),
                "{expected} in {problems:?}"
            );
        }
    }
}
