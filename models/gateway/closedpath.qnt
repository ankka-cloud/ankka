// -*- mode: Bluespec; -*-
// A closed path of an exposed service: a path rule with admitted ranges. The operator writes two
// kinds of object, a route that serves requests under the path and a policy that admits only the
// ranges, and the gateway's controller programs the proxies from whatever it last read. A route
// with no policy answers anyone, so the order the objects are written in, and the order they are
// taken away in, decides whether the path is ever open when nobody asked for that. "ruled" below
// is a route that serves the path while the member wants it closed; "open" one that serves it
// while they do not.
//
// The parties: a member, who applies descriptors and exposes; the operator, which makes one write
// per step towards what the member last stated; the gateway's controller, which at any moment
// programs the proxies from the objects as they then are and marks the policy accepted for the
// generation it read; and the operator again, reporting to the member that the protection holds.
//
// What the model leaves out: the request limit (a limit that is late lets requests through that
// the previous limit would also have let through, never a closed path); a change to a rule's
// ranges (one object written in place); a second closed path (each has its own rule and policy
// and they do not interact); and the proxies' own delay after the controller has programmed them.
//
// mirrors: nothing yet, the operator's EdgeRendering.actions and EdgeStatus.decide are not written
//
// check: routeFirst violates neverOpenUnasked
// check: policyRemovedFirst violates neverOpenUnasked
// check: staleAcceptance violates shownOnlyWhenClosed
// check: asPlanned holds neverOpenUnasked
// check: asPlanned holds shownOnlyWhenClosed
module closedpath {
  // The operator writes the policy before the route rule that needs it.
  const POLICY_BEFORE_RULE: bool
  // The operator takes the route rule away before the policy.
  const RULE_REMOVED_BEFORE_POLICY: bool
  // The operator reports that protection holds only for the generation the policy was accepted at.
  const ACCEPTANCE_NAMES_GENERATION: bool
  // How many times the member may change their mind.
  const CHANGES: int

  // What the member last stated: is the service exposed, and does its descriptor close the path.
  var wantExposed: bool
  var wantClosed: bool
  // Each change the member makes is a new generation of the resource.
  var generation: int

  // The objects as the cluster holds them. The route is "none", "open" (it has no rule for the
  // path, so the service's own rule serves it) or "ruled" (it has the path's rule).
  var route: str
  var policy: bool
  // The generation the policy was last written for.
  var policyGeneration: int

  // What the proxies are programmed with: the objects as the controller last read them.
  var liveRoute: str
  var livePolicy: bool
  // The generation of the policy the controller last marked accepted, or -1.
  var accepted: int

  // What the member is shown.
  var shownHolding: bool
  // True from the moment the member states the path open while exposed, until everything has
  // settled closed again: the only time an open path is something somebody asked for.
  var openAsked: bool

  // A request from outside the admitted ranges is answered under the path.
  val servedOpen = liveRoute == "open" or (liveRoute == "ruled" and not(livePolicy))
  // The objects are what the member last stated, and the proxies are programmed with them.
  val settled =
    if (not(wantExposed)) route == "none" and not(policy) and liveRoute == "none"
    else if (wantClosed) route == "ruled" and policy and liveRoute == "ruled" and livePolicy
    else route == "open" and not(policy) and liveRoute == "open"

  action init = all {
    wantExposed' = false,
    wantClosed' = true,
    generation' = 0,
    route' = "none",
    policy' = false,
    policyGeneration' = 0,
    liveRoute' = "none",
    livePolicy' = false,
    accepted' = -1,
    shownHolding' = false,
    openAsked' = false,
  }

  action unchangedCluster = all {
    route' = route,
    policy' = policy,
    policyGeneration' = policyGeneration,
  }

  action unchangedGateway = all {
    liveRoute' = liveRoute,
    livePolicy' = livePolicy,
    accepted' = accepted,
  }

  /// The member exposes or unexposes, or applies a descriptor that closes or opens the path.
  action memberChanges = all {
    generation < CHANGES,
    nondet exposed = Set(true, false).oneOf()
    nondet closed = Set(true, false).oneOf()
    all {
      exposed != wantExposed or closed != wantClosed,
      wantExposed' = exposed,
      wantClosed' = closed,
      openAsked' = (openAsked or (exposed and not(closed))),
    },
    generation' = generation + 1,
    shownHolding' = false,
    unchangedCluster,
    unchangedGateway,
  }

  /// The operator's pass, one write: towards an exposed service with a closed path.
  action operatorCloses = all {
    wantExposed and wantClosed,
    any {
      all {
        not(policy) or policyGeneration != generation,
        POLICY_BEFORE_RULE or route == "ruled",
        policy' = true,
        policyGeneration' = generation,
        route' = route,
      },
      all {
        route != "ruled",
        not(POLICY_BEFORE_RULE) or (policy and policyGeneration == generation),
        route' = "ruled",
        policy' = policy,
        policyGeneration' = policyGeneration,
      },
    },
    wantExposed' = wantExposed, wantClosed' = wantClosed, generation' = generation,
    shownHolding' = shownHolding, openAsked' = openAsked,
    unchangedGateway,
  }

  /// The operator's pass, one write: towards an exposed service whose path is open, or towards
  /// a service that is not exposed. The target route is "open" or "none".
  action operatorOpensOrRemoves = all {
    not(wantExposed and wantClosed),
    val target = if (wantExposed) "open" else "none"
    any {
      all {
        route != target,
        route' = target,
        policy' = policy,
        policyGeneration' = policyGeneration,
      },
      all {
        policy,
        not(RULE_REMOVED_BEFORE_POLICY) or route != "ruled",
        policy' = false,
        policyGeneration' = policyGeneration,
        route' = route,
      },
    },
    wantExposed' = wantExposed, wantClosed' = wantClosed, generation' = generation,
    shownHolding' = shownHolding, openAsked' = openAsked,
    unchangedGateway,
  }

  /// The gateway's controller programs the proxies from the objects as they are now, and marks
  /// the policy accepted when it has both the policy and the rule it attaches to.
  action gatewayPrograms = all {
    liveRoute' = route,
    livePolicy' = policy,
    accepted' = if (policy and route == "ruled") policyGeneration else accepted,
    wantExposed' = wantExposed, wantClosed' = wantClosed, generation' = generation,
    shownHolding' = shownHolding, openAsked' = openAsked,
    unchangedCluster,
  }

  /// The operator reads the policy's acceptance and reports that the protection holds.
  action operatorReports = all {
    wantExposed and wantClosed,
    route == "ruled" and policy,
    if (ACCEPTANCE_NAMES_GENERATION) accepted == generation and policyGeneration == generation
    else accepted >= 0,
    shownHolding' = true,
    wantExposed' = wantExposed, wantClosed' = wantClosed, generation' = generation,
    openAsked' = openAsked,
    unchangedCluster,
    unchangedGateway,
  }

  /// Everything has settled on a state in which the path is not open: an open path from here on
  /// is one nobody asked for.
  action settles = all {
    settled,
    not(wantExposed and not(wantClosed)),
    openAsked' = false,
    wantExposed' = wantExposed, wantClosed' = wantClosed, generation' = generation,
    shownHolding' = shownHolding,
    unchangedCluster,
    unchangedGateway,
  }

  action step = any {
    memberChanges, operatorCloses, operatorOpensOrRemoves, gatewayPrograms, operatorReports, settles,
  }

  /// A closed path is never answered to an address outside its ranges unless the member stated it
  /// open at some point since it last settled closed.
  /// Held by features/edge-protection/status.feature ("a path closed when a service is first
  /// exposed is never answered to an address outside its ranges").
  val neverOpenUnasked = servedOpen implies openAsked

  /// The member is never shown that protection holds while the proxies answer the path openly.
  /// Held by features/edge-protection/status.feature ("a path closed on a service that is already
  /// exposed is shown as waiting until the gateway accepts it").
  val shownOnlyWhenClosed = shownHolding implies not(servedOpen)
}

// The order nobody thinks about: the route rule first, then its policy.
module routeFirst {
  import closedpath(POLICY_BEFORE_RULE = false, RULE_REMOVED_BEFORE_POLICY = true,
    ACCEPTANCE_NAMES_GENERATION = true, CHANGES = 3).*
}

// Taking the policy away while the rule it guarded is still there.
module policyRemovedFirst {
  import closedpath(POLICY_BEFORE_RULE = true, RULE_REMOVED_BEFORE_POLICY = false,
    ACCEPTANCE_NAMES_GENERATION = true, CHANGES = 3).*
}

// Reporting from an acceptance that was true of an earlier generation.
module staleAcceptance {
  import closedpath(POLICY_BEFORE_RULE = true, RULE_REMOVED_BEFORE_POLICY = true,
    ACCEPTANCE_NAMES_GENERATION = false, CHANGES = 3).*
}

// The plan: the policy before the rule, the rule away before the policy, acceptance by generation.
module asPlanned {
  import closedpath(POLICY_BEFORE_RULE = true, RULE_REMOVED_BEFORE_POLICY = true,
    ACCEPTANCE_NAMES_GENERATION = true, CHANGES = 3).*
}
