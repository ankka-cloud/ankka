// -*- mode: Bluespec; -*-
// A closed path of an exposed service: a path rule with admitted ranges. The operator writes two
// objects, a route that serves requests under the path and a policy that admits only the ranges.
// The gateway's controller watches the two kinds apart, so it can see one write before another
// that was made first, and programs the proxies from whatever it has seen. A route whose policy it
// has not seen answers anyone.
//
// The parties: a member, who applies descriptors and exposes; the operator, which makes one write
// per step towards what the member last stated; the gateway's controller, which sees each kind of
// object when its own watch delivers it, programs the proxies from what it has seen and marks the
// policy accepted for the generation it saw; and the operator again, reporting to the member.
//
// The route is "none", "held" (it exists and has no backend: every request is answered by the
// gateway with an error) or "serving". It is the same route whether the path is open or closed:
// the policy alone closes the path.
//
// What the model leaves out: the request limit (a limit that is late lets through nothing the
// previous limit would not); a second closed path (they share one policy); the proxies' own delay after the controller has programmed
// them; and the moments after a member unexposes or opens the path, when an answer is something
// they asked for.
//
// mirrors: closedpath.order in operator/src/main/scala/ankka/operator/EdgeRendering.scala 05836163a78c
// mirrors: closedpath.report in operator/src/main/scala/ankka/operator/EdgeStatus.scala 343f491453a7
//
// check: routeFirst violates neverOpenUnasked
// check: policyFirstOnly violates neverOpenUnasked
// check: staleAcceptance violates shownOnlyWhenClosed
// check: asPlanned holds neverOpenUnasked
// check: asPlanned holds shownOnlyWhenClosed
module closedpath {
  // The operator writes the policy before the route that needs it.
  const POLICY_BEFORE_ROUTE: bool
  // A route made for a closed path has no backend until the gateway accepted the policy.
  const HELD_UNTIL_ACCEPTED: bool
  // The operator reports that protection holds only for the generation the policy was accepted at.
  const ACCEPTANCE_NAMES_GENERATION: bool
  // How many times the member may change their mind.
  const CHANGES: int

  // What the member last stated. Each change is a new generation.
  var wantExposed: bool
  var wantClosed: bool
  var generation: int

  // The objects as the cluster holds them: the policy is the generation it was written for, or -1.
  var route: str
  var policy: int
  // The generation the policy object's status says was accepted, or -1. It goes with the object.
  var accepted: int

  // The objects as the controller's two watches have delivered them.
  var seenRoute: str
  var seenPolicy: int

  // What the proxies are programmed with: the policy's generation, or -1.
  var liveRoute: str
  var livePolicy: int

  // What the member is shown.
  var shownHolding: bool
  // True from the moment the member states anything but "exposed, with the path closed" until
  // everything has settled on a state in which the path is not open.
  var openAsked: bool

  // A request from outside the admitted ranges is answered by the service under the path.
  val servedOpen = liveRoute == "serving" and livePolicy == -1

  val settled = and {
    seenRoute == route, seenPolicy == policy, liveRoute == route, livePolicy == policy,
    if (not(wantExposed)) route == "none" and policy == -1
    else if (wantClosed) route == "serving" and policy == generation
    else route == "serving" and policy == -1,
  }

  action init = all {
    wantExposed' = false, wantClosed' = true, generation' = 0,
    route' = "none", policy' = -1, accepted' = -1,
    seenRoute' = "none", seenPolicy' = -1,
    liveRoute' = "none", livePolicy' = -1,
    shownHolding' = false, openAsked' = false,
  }

  action sameMember = all {
    wantExposed' = wantExposed, wantClosed' = wantClosed, generation' = generation,
    openAsked' = openAsked,
  }
  action sameGateway = all {
    seenRoute' = seenRoute, seenPolicy' = seenPolicy,
    liveRoute' = liveRoute, livePolicy' = livePolicy,
  }

  /// The member exposes or unexposes, or applies a descriptor that closes or opens the path. A
  /// change that leaves both as they were is one to the rule's ranges.
  action memberChanges = all {
    generation < CHANGES,
    nondet exposed = Set(true, false).oneOf()
    nondet closed = Set(true, false).oneOf()
    all {
      wantExposed' = exposed,
      wantClosed' = closed,
      openAsked' = (openAsked or not(exposed and closed)),
    },
    generation' = generation + 1,
    shownHolding' = false,
    route' = route, policy' = policy, accepted' = accepted,
    sameGateway,
  }

  /// The operator writes the policy of a closed path.
  action operatorWritesPolicy = all {
    wantExposed and wantClosed,
    policy != generation,
    POLICY_BEFORE_ROUTE or route != "none",
    policy' = generation,
    route' = route, accepted' = accepted,
    shownHolding' = shownHolding,
    sameMember, sameGateway,
  }

  /// The operator writes the route of a closed path. One that does not exist is made held; one
  /// that already serves the service goes on serving it.
  action operatorWritesRoute = all {
    wantExposed and wantClosed,
    not(POLICY_BEFORE_ROUTE) or policy == generation,
    any {
      all { route == "none", route' = if (HELD_UNTIL_ACCEPTED) "held" else "serving" },
      all { route == "held", policy == generation, accepted == generation, route' = "serving" },
    },
    policy' = policy, accepted' = accepted,
    shownHolding' = shownHolding,
    sameMember, sameGateway,
  }

  /// The operator's pass towards a service that is not exposed, or whose path is open: the route,
  /// then the policy, whose acceptance goes with it.
  action operatorOpensOrRemoves = all {
    not(wantExposed and wantClosed),
    val target = if (wantExposed) "serving" else "none"
    any {
      all { route != target, route' = target, policy' = policy, accepted' = accepted },
      all { route == target, policy >= 0, policy' = -1, accepted' = -1, route' = route },
    },
    shownHolding' = shownHolding,
    sameMember, sameGateway,
  }

  /// One of the controller's watches delivers the latest of its kind.
  action gatewaySees = all {
    any {
      all { seenRoute != route, seenRoute' = route, seenPolicy' = seenPolicy },
      all { seenPolicy != policy, seenPolicy' = policy, seenRoute' = seenRoute },
    },
    liveRoute' = liveRoute, livePolicy' = livePolicy,
    route' = route, policy' = policy, accepted' = accepted,
    shownHolding' = shownHolding,
    sameMember,
  }

  /// The controller programs the proxies from what it has seen, and marks the policy it saw
  /// accepted when it also saw a route for it. A policy object that is gone takes no status.
  action gatewayPrograms = all {
    liveRoute' = seenRoute,
    livePolicy' = seenPolicy,
    accepted' = if (seenPolicy >= 0 and policy >= 0 and seenRoute != "none") seenPolicy else accepted,
    seenRoute' = seenRoute, seenPolicy' = seenPolicy,
    route' = route, policy' = policy,
    shownHolding' = shownHolding,
    sameMember,
  }

  /// The operator reads the policy's acceptance and reports that the protection holds.
  action operatorReports = all {
    wantExposed and wantClosed,
    route != "none" and policy >= 0,
    if (ACCEPTANCE_NAMES_GENERATION) accepted == generation and policy == generation
    else accepted >= 0,
    shownHolding' = true,
    route' = route, policy' = policy, accepted' = accepted,
    sameMember, sameGateway,
  }

  /// Everything has settled on a state in which the path is not open: an open path from here on
  /// is one nobody asked for.
  action settles = all {
    settled,
    not(wantExposed and not(wantClosed)),
    openAsked' = false,
    wantExposed' = wantExposed, wantClosed' = wantClosed, generation' = generation,
    shownHolding' = shownHolding,
    route' = route, policy' = policy, accepted' = accepted,
    sameGateway,
  }

  action step = any {
    memberChanges, operatorWritesPolicy, operatorWritesRoute, operatorOpensOrRemoves,
    gatewaySees, gatewayPrograms, operatorReports, settles,
  }

  /// A closed path is never answered by the service to an address outside its ranges, unless the
  /// member unexposed the service or stated the path open since it last settled.
  /// Held by features/edge-protection/status.feature ("a path closed when a service is first
  /// exposed is never answered to an address outside its ranges").
  val neverOpenUnasked = servedOpen implies openAsked

  /// The member is never shown that protection holds while the proxies are programmed with anything
  /// but the policy of what they last stated: none, or one that admits ranges they have taken away.
  /// Held by features/edge-protection/status.feature ("a path closed on a service that is already
  /// exposed is shown as waiting until the gateway accepts it").
  val shownOnlyWhenClosed = shownHolding implies livePolicy == generation
}

// The order nobody thinks about: the route first, then its policy.
module routeFirst {
  import closedpath(POLICY_BEFORE_ROUTE = false, HELD_UNTIL_ACCEPTED = false,
    ACCEPTANCE_NAMES_GENERATION = true, CHANGES = 3).*
}

// The policy written first and nothing waited for: the controller sees the route before it.
module policyFirstOnly {
  import closedpath(POLICY_BEFORE_ROUTE = true, HELD_UNTIL_ACCEPTED = false,
    ACCEPTANCE_NAMES_GENERATION = true, CHANGES = 3).*
}

// Reporting without asking which generation was accepted.
module staleAcceptance {
  import closedpath(POLICY_BEFORE_ROUTE = true, HELD_UNTIL_ACCEPTED = true,
    ACCEPTANCE_NAMES_GENERATION = false, CHANGES = 3).*
}

// The plan: the policy, a held route, its backend once the policy is accepted, acceptance by
// generation.
module asPlanned {
  import closedpath(POLICY_BEFORE_ROUTE = true, HELD_UNTIL_ACCEPTED = true,
    ACCEPTANCE_NAMES_GENERATION = true, CHANGES = 3).*
}
