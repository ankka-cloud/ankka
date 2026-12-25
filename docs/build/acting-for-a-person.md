---
title: Acting for a person
description: Let a service read what a person may read, as that person, with their leave — ask for a leave, take tokens under it, call other services and the control plane, and say on a route what a service acting for someone may open.
kind: guide
languages: [scala, java, kotlin, python, typescript, rust, go]
components: [http-endpoint]
related: [platform/acting-for-people.md, build/calling-services.md, build/http-endpoints.md, build/testing.md, build/local-projects.md]
---

# Acting for a person

A service calls other services as itself. When what it needs is *a person's* to read, such as their own orders or
the projects they are a member of, it can act for them instead, if they give it **leave**. An assistant that sits in on
a meeting asks the person who invited it, and for as long as the meeting lasts it reads what that person may
read, never more.

A leave is one service's, from one person, for a while. It only ever reads. The person can end it at any moment,
and everything done under it names both: the person as who it was for, and the service as who did it.

## Declare that the service acts for people

A service may ask for a leave only when its descriptor says so:

```json title="service.json"
{ "name": "assistant", "service": { "image": "assistant:1.0.0", "actsForPeople": true } }
```

Nothing else is made or configured: no client in an identity provider, no secret. The service is known by the
certificate the platform issues it. Whether an installation or an organization admits acting for people at all is
decided by its operator and its owners; see [Acting for people](../platform/acting-for-people.md).

## Ask, and act

The service asks for a leave and is given a **code**, which it shows the person. The person answers the code where
they are signed in: in the installation's console, at the address that comes with the code, or with
`ankka leaves give <code>`. A code is open for ten minutes.

Anyone the service shows a code to may answer it, so the outcome names the person who gave the leave as well as the
leave. Compare that person with whoever is asking before you act: what a service reads for a person is that person's,
and answering it to somebody else gives their data away. The person is known by their subject at the installation's
identity provider, so sign the people who ask in with that issuer. A service that lists another issuer too must also
check the principal's `issuer`: the same subject at another issuer is somebody else. These routes admit only people who are signed in, and act
under a leave only for the person who gave it:

/// tab | Scala

<!-- include: samples/shopping-cart/src/main/scala/shoppingcart/api/AssistantEndpoint.scala#acting-leaves -->
```scala
final class AssistantEndpoint(
    leaves: Leaves,
    authenticate: Acl,
    ordersOf: ActingClients => ServiceClient = _.service("orders")
) extends HttpEndpoint("/assistant"):

  // Only somebody signed in asks: what is read for a person is answered to that person.
  val acl: Acl = authenticate

  // Asks for a leave for one conversation, and answers the code to show the person.
  post("/{conversation}/leave") { (conversation: String) =>
    leaves.ask(LeaveTerms(conversation, lasts = Some(1.hour))).code
  }

  // What became of it. Once it is given, the outcome names the leave and the person it is from.
  get("/leaves/{code}") { (code: String) =>
    leaves.outcome(code) match
      case LeaveOutcome.Given(_, _, _) => "given"
      case LeaveOutcome.Open           => "not answered yet"
      case LeaveOutcome.Declined       => "declined"
      case LeaveOutcome.Lapsed         => "nobody answered in time"
  }

  // The leave given under a code, to the person who gave it and to nobody else.
  private def givenByCaller(code: String): String =
    leaves.outcome(code) match
      case LeaveOutcome.Given(leave, person, _)
          if request.principal.exists(_.subject == person.subject) =>
        leave
      case _ => throw HttpProblem(403, "you gave no leave under this code")

  // Reads the person's orders from another service, as the person.
  get("/orders/{code}") { (code: String) =>
    val leave = givenByCaller(code)
    try ordersOf(leaves.acting(leave)).getText("/customer/orders")
    catch case refused: LeaveRefused => throw HttpProblem(403, refused.reason) // they ended it, say
  }

  // Ends the leave when the conversation is over.
  post("/leaves/{code}/end") { (code: String) =>
    leaves.end(givenByCaller(code))
    Done: Done
  }
```

///

/// tab | Java

<!-- include: samples/shopping-cart-java/src/test/java/shoppingcart/javasdk/AssistantEndpoint.java#acting-leaves -->
```java
public class AssistantEndpoint extends HttpEndpoint {

  /** Only somebody signed in asks: what is read for a person is answered to that person. */
  @Override
  protected Acl acl() {
    return CustomerOrdersEndpoint.rule.get();
  }

  /** Asks for a leave for one conversation, and answers the code to show the person. */
  @Post("/assistant/{conversation}/leave")
  public String ask(String conversation) {
    var terms = LeaveTerms.of(conversation).withLasts(Duration.ofHours(1));
    return leaves().ask(terms).code();
  }

  /** What became of it. Once given, the outcome names the leave and the person it is from. */
  @Get("/assistant/leaves/{code}")
  public String outcome(String code) {
    return switch (leaves().outcome(code)) {
      case LeaveOutcome.Given given -> "given";
      case LeaveOutcome.Open open -> "not answered yet";
      case LeaveOutcome.Declined declined -> "declined";
      case LeaveOutcome.Lapsed lapsed -> "nobody answered in time";
    };
  }

  /** The leave given under a code, to the person who gave it and to nobody else. */
  private String givenByCaller(String code) {
    var caller = request().principal().orElseThrow().subject();
    if (leaves().outcome(code) instanceof LeaveOutcome.Given given
        && given.person().subject().equals(caller)) {
      return given.leave();
    }
    throw new ProblemException(Problem.forbidden("you gave no leave under this code"));
  }

  /** Reads the person's orders from another service, as the person. */
  @Get("/assistant/orders/{code}")
  public String orders(String code) {
    var leave = givenByCaller(code);
    try {
      return leaves().acting(leave).service("orders").getText("/customer/orders");
    } catch (LeaveRefused refused) {
      throw new ProblemException(refused.problem()); // the person ended it, say
    }
  }

  /** Ends the leave when the conversation is over. */
  @Post("/assistant/leaves/{code}/end")
  public Done end(String code) {
    leaves().end(givenByCaller(code));
    return Done.done();
  }
}
```

///

/// tab | Kotlin

<!-- include: sdks/kotlin/samples/shopping-cart/src/test/kotlin/shoppingcart/kotlin/samples/Acting.kt#acting-leaves -->
```kotlin
/** An assistant that reads a customer's orders for them, once they give it leave to. */
class AssistantEndpoint : HttpEndpoint() {

    /** Only somebody signed in asks: what is read for a person is answered to that person. */
    override fun acl(): Acl = CustomerOrdersEndpoint.rule()

    /** Asks for a leave for one conversation, and answers the code to show the person. */
    @Post("/assistant/{conversation}/leave")
    fun ask(conversation: String): String =
        leaves().ask(LeaveTerms.of(conversation).withLasts(Duration.ofHours(1))).code

    /** What became of it. Once given, the outcome names the leave and the person it is from. */
    @Get("/assistant/leaves/{code}")
    fun outcome(code: String): String =
        when (leaves().outcome(code)) {
            is LeaveOutcome.Given -> "given"
            is LeaveOutcome.Open -> "not answered yet"
            is LeaveOutcome.Declined -> "declined"
            is LeaveOutcome.Lapsed -> "nobody answered in time"
        }

    /** The leave given under a code, to the person who gave it and to nobody else. */
    private fun givenByCaller(code: String): String {
        val given = leaves().outcome(code) as? LeaveOutcome.Given
        if (given == null || given.person.subject != principal().orNull()?.subject) {
            throw ProblemException(Problem.forbidden("you gave no leave under this code"))
        }
        return given.leave
    }

    /** Reads the person's orders from another service, as the person. */
    @Get("/assistant/orders/{code}")
    fun orders(code: String): String {
        val leave = givenByCaller(code)
        return try {
            leaves().acting(leave).service("orders").getText("/customer/orders")
        } catch (refused: LeaveRefused) {
            throw ProblemException(refused.problem()) // the person ended it, say
        }
    }

    /** Ends the leave when the conversation is over. */
    @Post("/assistant/leaves/{code}/end")
    fun end(code: String): Done {
        leaves().end(givenByCaller(code))
        return Done.DONE
    }
}
```

///

/// tab | Python

<!-- include: sdks/python/examples/shopping_cart/acting.py#acting-leaves -->
```python
@post("/{meeting}/leave")
async def ask(self, meeting: str) -> str:
    """Asks for a leave. The person is shown the code, and answers it where they are signed in."""
    asked = await self.leaves.ask(meeting)
    return asked.code

@get("/leaves/{code}")
async def outcome(self, code: str) -> str:
    outcome = await self.leaves.outcome(code)
    match outcome:
        case LeaveGiven(_, person, bound):
            return f"{person.subject} gave it, until {bound:%H:%M}"
        case LeaveDeclined():
            return "declined"
        case LeaveLapsed():
            return "nobody answered in time"
        case _:
            return "not answered yet"

async def _given_by_caller(self, code: str) -> str:
    """The leave given under a code, to the person who gave it and to nobody else."""
    outcome = await self.leaves.outcome(code)
    caller = self.request.principal
    if isinstance(outcome, LeaveGiven) and caller and outcome.person.subject == caller.subject:
        return outcome.leave
    raise HttpProblem(403, "you gave no leave under this code")

@get("/orders/{code}")
async def orders(self, code: str) -> str:
    """The person's orders, as the orders service answers them to the person."""
    leave = await self._given_by_caller(code)
    try:
        return await self.leaves.acting(leave).service("orders").get_text("/orders/")
    except LeaveRefused as refused:  # the leave has ended: ``reason`` says how
        raise HttpProblem(409, refused.reason) from refused

@post("/leaves/{code}/end")
async def end(self, code: str) -> str:
    await self.leaves.end(await self._given_by_caller(code))
    return "ended"
```

///

/// tab | TypeScript

<!-- include: sdks/typescript/examples/shopping-cart/acting.ts#acting-leaves -->
```typescript
/** The leave given under a code, to the person who gave it and to nobody else. */
async function givenByCaller(ep: MeetingsEndpoint, code: string, caller: Principal | null): Promise<string> {
  const outcome = await ep.leaves.outcome(code)
  if (outcome.kind === "given" && outcome.person.subject === caller?.subject) return outcome.leave
  throw new HttpProblem(403, "you gave no leave under this code")
}

/** Reads a person's orders for a meeting, with their leave, and ends the leave with the meeting. */
export class MeetingsEndpoint extends Endpoint {
  static readonly prefix = "/meetings"
  static readonly acl = Acl.authenticated

  static readonly routes = {
    /** Asks for the leave; the person is shown the code, and gives the leave with it. */
    ask: post("/{meeting}/leave", s.string, async (ep: MeetingsEndpoint, req) => (await ep.leaves.ask({ reference: req.params.meeting })).code),

    /** What became of the request: `given` carries the leave, and the person it is from. */
    outcome: get("/leave/{code}", s.string, async (ep: MeetingsEndpoint, req) => (await ep.leaves.outcome(req.params.code)).kind),

    /** Calls the orders service as the person: the request carries a token under the leave. */
    orders: get("/orders/{code}", s.string, async (ep: MeetingsEndpoint, req) => {
      const leave = await givenByCaller(ep, req.params.code, req.principal)
      try {
        return await ep.leaves.acting(leave).service("orders").getText("/history/")
      } catch (e) {
        // The leave has ended, or was never this service's; the reason says which.
        if (e instanceof LeaveRefused) throw new HttpProblem(409, e.reason)
        throw e
      }
    }),

    end: post("/orders/{code}/end", s.string, async (ep: MeetingsEndpoint, req) => {
      await ep.leaves.end(await givenByCaller(ep, req.params.code, req.principal))
      return "ended"
    }),
  }
}
```

///

/// tab | Rust

<!-- include: sdks/rust/examples/shopping-cart/src/acting.rs#acting-leaves -->
```rust
/// An assistant that reads a person's orders during a meeting, once they give it leave to.
pub struct MeetingsEndpoint;

impl Endpoint for MeetingsEndpoint {
    const ENDPOINT_ID: &'static str = "MeetingsEndpoint";
    const PREFIX: &'static str = "/meetings";

    fn acl() -> Acl {
        Acl::Authenticated
    }

    fn routes() -> Routes<MeetingsEndpoint> {
        Routes::new()
            .post("/{meeting}/leave", ask_for_meeting)
            .get("/leaves/{code}", what_became)
            .get("/orders/{code}", orders_of_caller)
            .post("/leaves/{code}/end", end_of_caller)
    }
}

/// Asks for a leave, and answers the code to show the person.
async fn ask_for_meeting(request: &Request, (): ()) -> Result<String, HttpProblem> {
    let terms = LeaveTerms::new(request.path("meeting"));
    let asked = leaves(request)?.ask(terms).await;
    Ok(asked.map_err(refused)?.code)
}

/// What became of it.
async fn what_became(request: &Request) -> Result<String, HttpProblem> {
    let outcome = leaves(request)?.outcome(request.path("code")).await;
    let said = match outcome.map_err(refused)? {
        LeaveOutcome::Open => "not answered yet",
        LeaveOutcome::Declined => "declined",
        LeaveOutcome::Lapsed => "nobody answered in time",
        LeaveOutcome::Given { .. } => "given",
    };
    Ok(said.to_string())
}

/// The leave given under a code, to the person who gave it and to nobody else.
async fn given_by_caller(request: &Request) -> Result<String, HttpProblem> {
    let outcome = leaves(request)?.outcome(request.path("code")).await;
    let caller = request.principal().map(|p| p.subject.as_str());
    match outcome.map_err(refused)? {
        LeaveOutcome::Given { leave, person, .. } if caller == Some(person.subject.as_str()) => {
            Ok(leave)
        }
        _ => Err(HttpProblem::new(403, "you gave no leave under this code")),
    }
}

/// Reads the person's orders from another service, as the person: the client takes a token under
/// the leave and sends it.
async fn orders_of_caller(request: &Request) -> Result<String, HttpProblem> {
    let leave = given_by_caller(request).await?;
    let acting = leaves(request)?.acting(&leave);
    match acting.service("orders").get_text("/orders/").await {
        Ok(answer) => Ok(answer),
        // The leave has ended: no token was given under it, and nothing was sent.
        Err(ServiceError::Refused(refusal)) => Err(refused(refusal.into())),
        Err(e) => Err(HttpProblem::new(502, e.to_string())),
    }
}

/// Ends the leave when the meeting is over.
async fn end_of_caller(request: &Request, (): ()) -> Result<String, HttpProblem> {
    let leave = given_by_caller(request).await?;
    let ended = leaves(request)?.end(&leave).await;
    ended.map(|()| "ended".to_string()).map_err(refused)
}

fn leaves(request: &Request) -> Result<Leaves, HttpProblem> {
    let leaves = request.context().leaves();
    leaves.ok_or_else(|| HttpProblem::new(500, "a route may act for a person"))
}

/// What the control plane refuses is a 409 in its words.
fn refused(error: LeaveError) -> HttpProblem {
    match error {
        LeaveError::Refused(refusal) => HttpProblem::new(409, refusal.message),
        LeaveError::Unavailable(reason) => HttpProblem::new(503, reason),
    }
}
```

///

/// tab | Go

<!-- include: sdks/go/examples/shopping-cart/samples/acting.go#acting-leaves -->
```go
// givenByCaller is the leave given under a code, to the person who gave it and to nobody else.
func givenByCaller(ctx context.Context, req *ankka.Request) (string, error) {
	standing, err := ankka.LeaveOutcome(ctx, req.Param("code"))
	if err != nil {
		return "", err
	}
	if standing.State != ankka.LeaveGiven || standing.Person.Subject != req.Principal.Subject {
		return "", &ankka.HttpProblem{Status: http.StatusForbidden, Message: "you gave no leave under this code"}
	}
	return standing.Leave, nil
}

// MeetingsEndpoint is an assistant's, which reads a person's orders during a meeting.
var MeetingsEndpoint = ankka.NewEndpoint("/meetings", ankka.Authenticate(ankka.Issuer("corp")),
	// Ask for a leave, and show the person the code to answer. The reference is this service's own
	// word for what the leave is for.
	ankka.Post("/{meeting}/leave", func(ctx context.Context, req *ankka.Request, _ ankka.Unit) (string, error) {
		asked, err := ankka.AskLeave(ctx, ankka.LeaveTerms{Reference: req.Param("meeting"), Lasts: time.Hour})
		if err != nil {
			return "", err
		}
		return asked.Code, nil
	}),
	// What became of it: given, once the person has answered it.
	ankka.Get("/leaves/{code}", func(ctx context.Context, req *ankka.Request) (string, error) {
		standing, err := ankka.LeaveOutcome(ctx, req.Param("code"))
		return string(standing.State), err
	}),
	// Call another service as the person. A leave that has ended is refused, saying how it ended.
	ankka.Get("/orders/{code}", func(ctx context.Context, req *ankka.Request) (string, error) {
		leave, err := givenByCaller(ctx, req)
		if err != nil {
			return "", err
		}
		answer, err := ankka.CallServiceUnder(ctx, leave, "orders",
			ankka.ServiceRequest{Method: http.MethodGet, Path: "/orders/"})
		var refused *ankka.LeaveRefusedError
		if errors.As(err, &refused) {
			return "", &ankka.HttpProblem{Status: http.StatusConflict, Message: refused.Message}
		}
		if err != nil {
			return "", err
		}
		return string(answer.Body), nil
	}),
	// End it when the work is done, rather than leave it to its bound.
	ankka.Delete("/leaves/{code}", func(ctx context.Context, req *ankka.Request) (ankka.Done, error) {
		leave, err := givenByCaller(ctx, req)
		if err != nil {
			return ankka.Done{}, err
		}
		return ankka.Done{}, ankka.EndLeave(ctx, leave)
	}),
)
```

///

A leave is asked for with a **reference**: the service's own word for what it is for, up to 200 characters. The
person is shown it, and everything done under the leave carries it, so make it one that finds the conversation or the
job again. A leave may also be asked for with:

- **the organizations it reaches**, by id. Without them it reaches every organization the person is a member of. In
  Python, TypeScript, Rust and Go an empty list is refused, because it would reach every organization;
- **how long it lasts**, up to the installation's bound, eight hours unless its operator says otherwise. Without it,
  the leave lasts as long as the bound.

Keep the leave's id with the conversation it belongs to, in an entity or a workflow, and end the leave when the
work is done rather than leave it to its bound. A request to the leave client blocks as any call to another service
does, and is available wherever a component may [call another service](calling-services.md): an endpoint, a workflow's
step, a consumer, a timed action and an agent's tool, but not an entity or a view.

`acting(leave)` gives two kinds of client:

- **another service**, by name, in this project or another. The request carries a token for the person. A route that
  authenticates people admits it as the person, so a service of another project needs no
  [grant](../platform/cross-project-access.md) for it;
- **the control plane**, for any `GET` route the person may read: `/projects/shop`, say. A route that changes
  something is refused, and so is anything outside the organizations the leave reaches.

The person's own rights are the limit throughout: what they may not read, the service may not read for them, and
someone who leaves an organization takes every leave's reach into it with them. A leave from a platform administrator
reaches the organizations they are a member of, and carries none of their administrator's standing.

### Tokens

Behind `acting(leave)` is a token that lives five minutes. The runtime takes one when it is needed and keeps it until
about a minute before its life ends. `token(leave)` answers the same one, for a call made some other way. A token
is a secret: never log it, store it or send it anywhere but to the platform's services.

In a cluster a token works only from the service it was issued to. The control plane and every service compare the
service it names with the certificate of the one that sends it, and refuse any other: a service you call cannot use
the token it was sent, and neither can a request that comes in through the gateway.

When the service ends a leave, it hands out no token from that moment. When the *person* ends it, the control
plane refuses its tokens within seconds, and other services admit one already taken until its life ends: at most
six minutes, the five it lives and the minute their clocks may differ by.

### When it is refused

A refusal is an error of its own, `LeaveRefused` (`LeaveRefusedError` in Go), whose reason is a sentence to show:
`the leave was ended by the person`, or `at its bound`, `by the service`, `with its service` or `by a refusal of
acting for people`. Handle it: a leave can end between any two calls. Left to escape a route in Scala, Java or
Kotlin it is answered `500`. `LeavesUnavailable` means that no control plane answered, and trying again may help.

`reads(leave)` says how often each thing was read on the control plane under the leave, answered and refused apart,
which lets a service show what it based an answer on. It does not count requests to other services.

## What a route sees

A route that authenticates its users (see
[Verify your users' tokens](http-endpoints.md#verify-your-users-tokens)) and lists the installation's issuer needs no
change to be read this way. Its principal is the person, as ever. Beside it is the **acting service**, absent when the
person sent the request themselves:

/// tab | Scala

<!-- include: samples/shopping-cart/src/main/scala/shoppingcart/api/CustomerOrdersEndpoint.scala#acting-service -->
```scala
// The principal is the person either way; `acting` is the service that asked for them.
get("/orders") { () =>
  principal.acting match
    case Some(service) =>
      s"the orders of ${principal.subject}, read by ${service.project}/${service.service} " +
        s"for ${service.reference}"
    case None => s"the orders of ${principal.subject}"
}
```

///

/// tab | Java

<!-- include: samples/shopping-cart-java/src/test/java/shoppingcart/javasdk/CustomerOrdersEndpoint.java#acting-service -->
```java
/** The principal is the person either way; {@code acting} is the service that asked for them. */
@Get("/customer/orders")
public String orders() {
  var person = principal().orElseThrow();
  return person
      .acting()
      .map(
          service ->
              "the orders of "
                  + person.subject()
                  + ", read by "
                  + service.project()
                  + "/"
                  + service.service()
                  + " for "
                  + service.reference())
      .orElse("the orders of " + person.subject());
}
```

///

/// tab | Kotlin

<!-- include: sdks/kotlin/samples/shopping-cart/src/test/kotlin/shoppingcart/kotlin/samples/Acting.kt#acting-service -->
```kotlin
/** The principal is the person either way; `acting` is the service that asked for them. */
@Get("/customer/orders")
fun orders(): String {
    val person = checkNotNull(principal().orNull())
    val service = person.actingOrNull ?: return "the orders of ${person.subject}"
    return "the orders of ${person.subject}, read by ${service.project}/${service.service} for ${service.reference}"
}
```

///

/// tab | Python

<!-- include: sdks/python/examples/shopping_cart/acting.py#acting-service -->
```python
@get("/")
def orders(self) -> str:
    """The person is the principal either way; ``acting`` is the service that asked for them."""
    person = self.request.principal
    assert person is not None, "an authenticated route is handed its principal"
    if person.acting is None:
        return f"orders of {person.subject}"
    acting = person.acting
    return f"orders of {person.subject}, read by {acting.project}/{acting.service} for {acting.reference}"
```

///

/// tab | TypeScript

<!-- include: sdks/typescript/examples/shopping-cart/acting.ts#acting-service -->
```typescript
/** A person's orders, read by the person or by a service they gave leave to act for them. */
export class HistoryEndpoint extends Endpoint {
  static readonly prefix = "/history"
  static readonly acl = Acl.authenticated

  static readonly routes = {
    orders: get("/", s.string, (_ep: HistoryEndpoint, req) => {
      const person = req.principal!
      const by = person.acting
      return by === null ? `${person.subject}'s orders` : `${person.subject}'s orders, read by ${by.service} for ${by.reference}`
    }),
  }
}
```

///

/// tab | Rust

<!-- include: sdks/rust/examples/shopping-cart/src/acting.rs#acting-service -->
```rust
/// Who asks: the person, and the service acting for them under their leave. There is none when the
/// person sent their own token.
async fn who(request: &Request) -> Result<String, HttpProblem> {
    let person = request
        .principal()
        .ok_or_else(|| HttpProblem::new(401, "an authenticated route is handed its principal"))?;
    let acting = person.acting().map(|acting| {
        json!({
            "project": acting.project,
            "service": acting.service,
            "leave": acting.leave,
            "reference": acting.reference,
            "allows": acting.allows,
        })
    });
    Ok(json!({ "subject": person.subject, "acting": acting }).to_string())
}
```

///

/// tab | Go

<!-- include: sdks/go/examples/shopping-cart/samples/acting.go#acting-service -->
```go
// The principal is the person whoever sent the request; Acting is the service that sent it for
// them, and nil when they sent it themselves.
ankka.Get("/", func(_ context.Context, req *ankka.Request) (string, error) {
	person := req.Principal
	if by := person.Acting; by != nil {
		return fmt.Sprintf("the orders of %s, for %s/%s (%s)",
			person.Subject, by.Project, by.Service, by.Reference), nil
	}
	return "the orders of " + person.Subject, nil
}),
```

///

The acting service has its `project` and `service`, the `leave`, the leave's `reference` and what it `allows`, which is
always `read`. The principal has the person's subject and name and no roles: a token under a leave carries none, so a
route that decides by role refuses it. A route that must know more about the person looks it up by subject.

The issuer the person signed in with must be one the service lists. A token under a leave from anyone else is
answered `401`, `issuer not accepted`. An audience the service requires of that issuer's own tokens is not required of
a token under a leave, so a service that lists the issuer to admit the users of one client admits people through leaves too.

## What a read-only leave opens

A leave is read only, and the runtime holds every route to that before a handler runs. It opens a plain `GET` route,
by `GET` or by `HEAD`, and nothing else, unless the route's author says that the route only reads. A search that takes
its question in a `POST` is the usual case. A route can also refuse a service acting for a person altogether:

/// tab | Scala

<!-- include: samples/shopping-cart/src/main/scala/shoppingcart/api/CustomerOrdersEndpoint.scala#acting-marks -->
```scala
// A search that is a POST: it changes nothing, so a read-only leave opens it.
onlyReading {
  described(_.answersForCaller) {
    postBody("/orders/search")((text: String) => s"${principal.subject}'s orders of $text")
  }
}

// Answered to the person's own token, and to no service acting for them.
refusingActingServices {
  get("/addresses")(() => "1 Analytical Row")
}
```

///

/// tab | Java

<!-- include: samples/shopping-cart-java/src/test/java/shoppingcart/javasdk/CustomerOrdersEndpoint.java#acting-marks -->
```java
/** A search that is a POST: it changes nothing, so a read-only leave opens it. */
@Post("/customer/orders/search")
@OnlyReads
@AnswersForCaller
public List<String> search(@Body String text) {
  return List.of(principal().orElseThrow().subject() + "'s order of " + text);
}

/** Answered to the person's own token, and to no service acting for them. */
@Get("/customer/addresses")
@RefusesActingServices
public List<String> addresses() {
  return List.of("1 Analytical Row");
}
```

///

/// tab | Kotlin

<!-- include: sdks/kotlin/samples/shopping-cart/src/test/kotlin/shoppingcart/kotlin/samples/Acting.kt#acting-marks -->
```kotlin
override fun routes() = routes {
    // A search that is a POST: it changes nothing, so a read-only leave opens it.
    onlyReading {
        described({ answersForCaller(); answers<FoundOrders>() }) {
            post<String>("/customer/orders/search") { text ->
                FoundOrders(listOf("${request.principal().get().subject}'s order of $text"))
            }
        }
    }
    // Answered to the person's own token, and to no service acting for them.
    refusingActingServices {
        get("/customer/addresses") { Address("1 Analytical Row") }
    }
}
```

///

/// tab | Python

<!-- include: sdks/python/examples/shopping_cart/acting.py#acting-marks -->
```python
# A read-only leave opens every GET. It opens a route of another method only when the route says
# that it changes nothing.
@post("/search", only_reads=True)
def search(self, words: str) -> str:
    return f"orders matching {words}"

# For the person alone: a service acting for them is refused, whatever its leave allows.
@get("/payment-methods", refuses_acting=True)
def payment_methods(self) -> str:
    return "visa"
```

///

/// tab | TypeScript

<!-- include: sdks/typescript/examples/shopping-cart/acting.ts#acting-marks -->
```typescript
/** What each route is to a service acting for a person under a read-only leave. */
export class AccountOrdersEndpoint extends Endpoint {
  static readonly prefix = "/account-orders"
  static readonly acl = Acl.authenticated

  static readonly routes = {
    // A GET only reads, so the leave opens it. A POST is refused, unless its author says it only reads.
    list: get("/", s.string, () => "every order"),
    place: post("/", s.string, () => "placed"),
    search: post("/search", s.string, s.string, (_ep: AccountOrdersEndpoint, _req, text) => `orders with ${text}`, { onlyReads: true }),
    // Answered to the person, and to no service acting for them.
    card: get("/card", s.string, () => "the card on file", { refusesActing: true }),
  }
}

/** The same marks on the endpoint are every route's, unless a route states its own. */
export class ReportsEndpoint extends Endpoint {
  static readonly prefix = "/reports"
  static readonly acl = Acl.authenticated
  static readonly onlyReads = true

  static readonly routes = {
    run: post("/run", s.string, () => "the report"),
    schedule: post("/schedule", s.string, () => "scheduled", { onlyReads: false }),
  }
}
```

///

/// tab | Rust

<!-- include: sdks/rust/examples/shopping-cart/src/acting.rs#acting-marks -->
```rust
fn orders(routes: Routes<PrivateEndpoint>) -> Routes<PrivateEndpoint> {
    routes
        // Answered to the person and to nobody acting for them.
        .get("/mine", async |_: &Request| Ok("mine".to_string()))
        .refusing_acting()
        // A read-only leave opens a GET, and a route of another method only when it is marked.
        .post("/orders", async |_: &Request, (): ()| {
            Ok("placed".to_string())
        })
        .post("/orders/search", async |_: &Request, (): ()| {
            Ok("found".to_string())
        })
        .only_reads()
        // Marked by its author, though it records that the order was viewed.
        .post("/orders/{id}/viewed", viewed)
        .only_reads()
}
```

///

/// tab | Go

<!-- include: sdks/go/examples/shopping-cart/samples/acting.go#acting-marks -->
```go
// A read-only leave opens a GET. This POST only reads, and says so, so a leave opens it too.
ankka.Post("/search", func(_ context.Context, req *ankka.Request, term string) (string, error) {
	return req.Principal.Subject + "'s orders of " + term, nil
}).OnlyReads(),
// Answered to the person alone: a service acting for them is refused, and no handler runs.
ankka.Get("/addresses", func(_ context.Context, req *ankka.Request) (string, error) {
	return "the addresses of " + req.Principal.Subject, nil
}).RefusesActing(),
```

///

| Mark | Does |
|---|---|
| only reads | A read-only leave opens the route, whatever its method. It is the author's word: nothing checks that the handler changes nothing. |
| refuses acting services | A service acting for a person is refused, `403`, whatever its leave allows. The person's own token is admitted as before. |
| answers for its caller | Written in the route's [OpenAPI document](openapi.md#describing-what-the-types-do-not-say), for a reader deciding what to call: what the route answers depends on who asks. It changes nothing the route does. |

The first two can be put on a whole endpoint as well as on a route. The third belongs to Scala, Java and Kotlin, the
languages an OpenAPI document is written for. A gRPC endpoint in Scala, Java or Kotlin has the first two for its methods; without the
mark, a read-only leave opens none of them. A read-only leave never opens a [socket](http-endpoints.md#sockets) or an
MCP tool, marked or not, and `@OnlyReads` on an MCP endpoint in Java or Kotlin is refused when the service starts.

A stream answered to a service acting for a person ends when the token it was opened with does.

A refusal is `403`, says which rule it was, and is recorded as refused, never as failed:

| Answer | Because |
|---|---|
| `the leave is read only` | the route is neither a plain `GET` nor marked as only reading |
| `this route admits no service acting for a person` | the route refuses acting services |
| `this organization refuses acting for people` | an owner of the organization the service belongs to said so |
| `the leave does not reach this organization` | the leave names organizations, and this service's is not among them |

A route that admits both people and services by their certificates, `Acl.anyOf` in Scala, refuses here too: the calling
service is not then admitted as itself.

## Who did it

Everything recorded because of a request made under a leave names the acting service beside the person: the
[attribution](event-sourced-entities.md) of an event, the entry span's `acting` and `leave` in a
[trace](../operate/telemetry.md), and the control plane's own history.

## Test it

A test calls a route as a person, or as a service acting for one, with no issuer and no token:

/// tab | Scala

<!-- include: samples/shopping-cart/src/test/scala/shoppingcart/ActingSuite.scala#acting-kit -->
```scala
// The person may do both; the service acting for them may only read.
val ada    = testKit.asPerson("ada")
val acting = testKit.asActing("ada", "support", "assistant", "chat-7")

val (_, read) = send(orders, "GET", "/customer/orders", Some(acting))
assertEquals(read, "the orders of ada, read by support/assistant for chat-7")
assertEquals(send(orders, "POST", "/customer/orders", Some(ada))._1, 200)
assertEquals(send(orders, "POST", "/customer/orders", Some(acting))._1, 403)
```

///

/// tab | Java

<!-- include: samples/shopping-cart-java/src/test/java/shoppingcart/javasdk/ActingChecks.java#acting-kit -->
```java
/** The person may do both; the service acting for them may only read. */
public static void personAndActingService(AnkkaTestKit kit) throws Exception {
  var ada = kit.asPerson("ada");
  var assistant = kit.asActing("ada", "support", "assistant", "chat-7");

  var read = send(kit, "GET", "/customer/orders", assistant);
  check(read.body().equals("the orders of ada, read by support/assistant for chat-7"), read);
  var placed = send(kit, "POST", "/customer/orders", ada);
  check(placed.statusCode() == 200, placed);
  var refused = send(kit, "POST", "/customer/orders", assistant);
  check(refused.statusCode() == 403, refused);
}

/** The service asks, the test answers for the person, and the service has its leave. */
public static String givenLeave(AnkkaTestKit kit) throws Exception {
  var ada = kit.asPerson("ada");
  send(kit, "POST", "/assistant/chat-7/leave", ada);
  var asked = kit.leaves().next();
  kit.leaves().give(asked.code(), "ada");

  var outcome = send(kit, "GET", "/assistant/leaves/" + asked.code(), ada);
  check(outcome.body().equals("given"), outcome);
  return asked.code();
}
```

///

/// tab | Kotlin

<!-- include: sdks/kotlin/samples/shopping-cart/src/test/kotlin/shoppingcart/kotlin/samples/ActingSamplesTest.kt#acting-kit -->
```kotlin
/** The person may do both; the service acting for them may only read. */
@Test
fun `a person places an order, and a service acting for them only reads`() {
    val ada = mapOf(kit.asPerson("ada").toPair())
    val assistant = mapOf(kit.asActing("ada", "support", "assistant", "chat-7").toPair())

    val read = kit.get("/customer/orders", assistant)
    assertEquals("the orders of ada, read by support/assistant for chat-7", read.body)
    assertEquals(200, kit.send("POST", "/customer/orders", headers = ada).status)
    assertEquals(403, kit.send("POST", "/customer/orders", headers = assistant).status)
}

/** The service asks, the test answers for the person, and the service has its leave. */
private fun givenLeave(): String {
    val ada = mapOf(kit.asPerson("ada").toPair())
    kit.send("POST", "/assistant/chat-7/leave", headers = ada)
    val asked = kit.leaves().next()
    kit.leaves().give(asked.code, "ada")
    assertEquals("given", kit.get("/assistant/leaves/${asked.code}", ada).body)
    return asked.code
}
```

///

/// tab | Python

<!-- include: sdks/python/examples/shopping_cart/test_acting.py#acting-kit -->
```python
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
```

///

/// tab | TypeScript

<!-- include: sdks/typescript/examples/shopping-cart/acting.test.ts#acting-kit -->
```typescript
test("the test kit is a person and an acting service in every language", async () => {
  const service = Ankka.service().register(HistoryEndpoint).register(AccountOrdersEndpoint)
  const kit = await AnkkaTestKit.start(service)
  try {
    const ada = kit.personHeaders("ada")
    const smith = kit.actingHeaders("ada", { project: "meetings", service: "smith", reference: "meeting-42" })
    assert.equal((await kit.http.get("/history/", ada)).text(), "ada's orders")
    assert.equal((await kit.http.get("/history/", smith)).text(), "ada's orders, read by smith for meeting-42")
    // The sidecar holds the acting service to the marks: a read-only leave places no order.
    assert.equal((await kit.http.post("/account-orders/search", "ink", smith)).text(), "orders with ink")
    assert.equal((await kit.http.post("/account-orders/", undefined, smith)).status, 403)
    assert.equal((await kit.http.get("/account-orders/card", smith)).status, 403)
    assert.equal((await kit.http.get("/account-orders/card", ada)).status, 200)
  } finally {
    await kit.stop()
  }
})

test("the test gives the leave the service asks for", async () => {
  const orders = await standInForOrders()
  const kit = await AnkkaTestKit.start(Ankka.service().register(MeetingsEndpoint), { env: orders.env })
  try {
    const ada = kit.personHeaders("ada")
    await kit.http.post("/meetings/meeting-42/leave", undefined, ada)
    const asked = await kit.leaves.next()
    assert.equal(asked.reference, "meeting-42")
    await kit.leaves.give(asked.code, "ada")
    assert.equal((await kit.http.get(`/meetings/leave/${asked.code}`, ada)).text(), "given")
    assert.equal((await kit.http.get(`/meetings/orders/${asked.code}`, ada)).text(), "ada's orders")
  } finally {
    await kit.stop()
    await orders.stop()
  }
})
```

///

/// tab | Rust

<!-- include: sdks/rust/examples/shopping-cart/tests/acting.rs#acting-kit -->
```rust
#[test]
fn the_test_kit_is_a_person_and_an_acting_service_in_every_language() {
    let kit = AnkkaTestKit::start(Process::of(build)).unwrap();
    let person = kit.person_header("ada");
    let acting = kit.acting_header("ada", "meetings", "smith", "meeting-42");
    let send = |method: &str, path: &str, header: &(String, String)| {
        let request = kit.http().request(method, path);
        request.header(&header.0, &header.1).send().unwrap()
    };

    // The person themselves.
    let who = json_of(send("GET", "/private/acting", &person));
    assert_eq!(who, json!({ "subject": "ada", "acting": null }));
    assert_eq!(send("GET", "/private/mine", &person).status, 200);

    // A service acting for them, under a read-only leave: what the marks say is applied.
    let who = json_of(send("GET", "/private/acting", &acting));
    assert_eq!(who["subject"], "ada");
    assert_eq!(who["acting"]["service"], "smith");
    assert_eq!(send("GET", "/private/mine", &acting).status, 403);
    assert_eq!(send("POST", "/private/orders", &acting).status, 403);
    assert_eq!(send("POST", "/private/orders/search", &acting).status, 200);

    // The service asks for a leave, and the test answers for the person asked.
    let ask = |reference: &str| {
        let request = kit.http().post("/private/leaves");
        let asked = request.header(&person.0, &person.1).text(reference).send();
        assert_eq!(asked.unwrap().status, 200);
        let asked = kit.leaves().next().unwrap();
        assert_eq!(asked.reference, reference);
        asked.code
    };
    let given = ask("meeting-42");
    let leave = kit.leaves().give(&given, "ada").unwrap();
    let outcome = |code: &str| {
        let path = format!("/private/leaves/requests/{code}");
        json_of(send("GET", &path, &person))
    };
    assert_eq!(outcome(&given)["leave"], leave.as_str());

    let declined = ask("meeting-43");
    kit.leaves().decline(&declined).unwrap();
    assert_eq!(outcome(&declined)["state"], "declined");

    // Ended by the person: no token is given under it. One taken before serves out its life.
    let token = format!("/private/leaves/{leave}/token");
    kit.leaves().end(&leave).unwrap();
    assert_eq!(send("POST", &token, &person).status, 409);
}
```

///

/// tab | Go

<!-- include: sdks/go/examples/shopping-cart/samples/acting_slow_test.go#acting-kit -->
```go
func TestTheOrdersAreReadByAPersonAndByAServiceActingForThem(t *testing.T) {
	// The issuer is listed and never asked: the kit's headers stand in for its tokens.
	kit := testkit.StartT(t, ankka.NewService(OrdersEndpoint, MeetingsEndpoint), testkit.Env(map[string]string{
		"ANKKA_AUTH_ISSUERS":       "corp",
		"ANKKA_AUTH_CORP_ISSUER":   "https://corp.invalid",
		"ANKKA_AUTH_CORP_JWKS_URL": "https://corp.invalid/jwks.json",
		"ANKKA_AUTH_CORP_AUDIENCE": "orders",
	}))
	ctx := t.Context()
	ada := kit.PersonHeader("ada", "corp")
	smith := kit.ActingHeader("ada", "corp", "meetings", "smith", "meeting-42")

	for _, c := range []struct {
		who          http.Header
		method, path string
		status       int
	}{
		{ada, "GET", "/orders/", 200},
		{smith, "GET", "/orders/", 200},
		{smith, "POST", "/orders/search", 200},
		{ada, "GET", "/orders/addresses", 200},
		{smith, "GET", "/orders/addresses", 403},
	} {
		r, err := kit.HTTP().Do(ctx, c.method, c.path, "pens", c.who)
		if err != nil || r.Status != c.status {
			t.Fatalf("%s %s answered %+v, %v", c.method, c.path, r, err)
		}
	}

	// A leave the service asks for is given by the test, as the person would.
	if _, err := kit.HTTP().Do(ctx, "POST", "/meetings/meeting-42/leave", nil, ada); err != nil {
		t.Fatal(err)
	}
	asked, err := kit.Leaves().Next(ctx)
	if err != nil || asked.Reference != "meeting-42" {
		t.Fatalf("the service asked for %+v, %v", asked, err)
	}
	if _, err := kit.Leaves().Give(ctx, asked.Code, "ada"); err != nil {
		t.Fatal(err)
	}
	if r, err := kit.HTTP().Do(ctx, "GET", "/meetings/leaves/"+asked.Code, nil, ada); err != nil || r.Text() != "given" {
		t.Fatalf("the service learned %+v, %v", r, err)
	}
}
```

///

The kit also answers for the person when the service under test asks for a leave: it lists what was asked for, gives
or declines it, and ends it. In Python, TypeScript and Rust the kit lists an issuer of its own when the test names
none, so an authenticated route starts; in Go, name one in the kit's `Env`. See [Testing](testing.md#as-a-person-and-as-a-service-acting-for-one).

On a developer's machine, `ankka local up` stands in for the control plane, and
[`ankka local leaves give`](local-projects.md#people-and-leaves) answers for a person named in `local.json`.
