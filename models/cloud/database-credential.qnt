// -*- mode: Bluespec; -*-
// A managed database's credential (feature 071): the operator asks for a generation of it, the cloud
// provider makes a login, writes it into a Secret neither can read, and reports it; the service's
// instances start with whatever the Secret holds; and the login replaced is ended after the grace.
// Beside it, the one thing a provider removes: a database host made for a rehearsal.
//
// Three parties and no common clock. The provider may stop between any two of its steps and knows
// afterwards only what the database, the request's status and the conflict on a create tell it. A pass
// of the operator may be late, and an instance may start at any moment for a reason of its own.
//
// What the model leaves out: a service deleted and applied again (its Secret outlives it, and a
// provider that is told "already there" for a request it never answered ends nothing, held by
// ScriptedCloudProviderSuite); the length of the grace, which is only "passed" or not; and the
// length of a rollout, which the grace must be longer than.
//
// Bounds: three generations, six logins, two instances.
//
// mirrors: credential.decide in operator/src/main/scala/ankka/operator/ManagedDatabases.scala a6f90509d109
// mirrors: credential.provider in operator/src/test/scala/ankka/operator/cloud/ScriptedDatabases.scala ad2a5c402a50
// mirrors: credential.sweep in operator/src/test/scala/ankka/operator/cloud/ScriptedDatabases.scala be410ea583b0
//
// check: asBuilt holds neverStartsEnded
// check: asBuilt holds replacedIsEnded
// check: asBuilt holds oneLoginPerGeneration
// check: asBuilt holds onlyRehearsalsRemoved
// check: asBuilt holds worksThroughTheGrace
// check: asBuilt holds notPutOff
// check: namedByGeneration violates neverStartsEnded
// check: endedAtTheWrite violates worksThroughTheGrace
// check: aReissuePutsItOff violates notPutOff
// check: timedByTheLastReport violates worksThroughTheGrace
// check: removesWhatIsAsked violates onlyRehearsalsRemoved
module credential {
  // A login's name is its generation's alone, so making it again after a restart is making it anew:
  // the password in the Secret stops working. The arrangement as first written.
  const NAMED_BY_GENERATION: bool
  // The replaced login is ended when the new one is written, not a grace after it is reported.
  const ENDS_AT_WRITE: bool
  // A provider that removes whatever host a request asks it to.
  const REMOVES_ANY: bool
  // A login replaced is timed by the newest report alone, so issuing again before its grace has passed
  // begins the wait afresh: a leaked login is kept alive by the very command that should end it.
  const PUTS_OFF: bool
  // Every login not in the Secret is timed by the report that stands when the next is written, the
  // one just replaced included, whose instances have not been told of another yet.
  const TIMES_ALL: bool

  pure val Generations = 3
  pure val Logins = 6
  pure val Instances = Set(1, 2)

  // `marked`: the provider wrote on the login, in the database, that the Secret holds it.
  // `by`: the generation that replaced it, written beside it when that one was marked; 0 is none.
  // `timer`: once the report of the generation that replaced it is known and another is to be
  // reported over it, when it ends is written on the login: no later report moves it.
  type Login = { id: int, gen: int, live: bool, marked: bool, by: int, timer: str }

  // What the operator asks, on the request.
  var asked: int
  // What the provider reported in place, on the request's status; 0 is nothing yet.
  var reported: int
  // The login the Secret holds; 0 when there is no Secret. Nobody in the model reads it but an
  // instance that starts.
  var secret: int
  // The login the Secret held before the one now in it.
  var replaced: int
  // The logins the database knows, and the provider's place in an attempt: what it would lose.
  var logins: Set[Login]
  var place: { step: str, login: int, gen: int }
  // Whether the grace has passed since the report now standing, and the provider has acted on it.
  var gracePassed: bool
  var swept: bool
  // The login each instance started with, the generation on the pod template, and whether any
  // instance ever started with a login that had been ended.
  var running: int -> int
  var rolled: int
  var startedEnded: bool
  // Every report made: a generation, and the login then in the Secret.
  var reports: Set[{ gen: int, login: int }]
  // The purposes of the hosts removed.
  var removed: Set[str]

  pure val idle = { step: "Idle", login: 0, gen: 0 }
  def isLive(id: int): bool = logins.exists(l => l.id == id and l.live)

  action init = all {
    asked' = 1, reported' = 0, secret' = 0, replaced' = 0, logins' = Set(), place' = idle,
    gracePassed' = false, swept' = false,
    running' = Instances.mapBy(i => 0), rolled' = 0, startedEnded' = false,
    reports' = Set(), removed' = Set(),
  }

  action keepProvider = all { logins' = logins, place' = place, secret' = secret, replaced' = replaced }
  action keepReport = all {
    reported' = reported, reports' = reports, gracePassed' = gracePassed, swept' = swept,
  }
  action keepService = all { running' = running, rolled' = rolled, startedEnded' = startedEnded }
  action keepHosts = removed' = removed

  /// A member asks for the credential to be issued again.
  action ask = all {
    asked < Generations,
    asked' = asked + 1,
    keepProvider, keepReport, keepService, keepHosts,
  }

  /// The provider makes a login for the generation asked, which its status does not say is in place.
  action make = all {
    place.step == "Idle",
    reported < asked,
    logins.size() < Logins,
    val id = logins.size() + 1
    all {
      // One made under the same name has its password changed, so the one before it is no login.
      logins' = logins
        .map(l => if (NAMED_BY_GENERATION and l.gen == asked) { ...l, live: false } else l)
        .union(Set({ id: id, gen: asked, live: true, marked: false, by: 0, timer: "No" })),
      place' = { step: "Made", login: id, gen: asked },
    },
    secret' = secret, replaced' = replaced, asked' = asked,
    keepReport, keepService, keepHosts,
  }

  /// The login is offered to the Secret: created when nothing was ever reported, and the answer
  /// "already there" ends the login just made and takes every mark away; patched when a generation was raised.
  action write = all {
    place.step == "Made",
    if (reported == 0 and secret != 0) all {
      secret' = secret, replaced' = replaced,
      logins' = logins.map(l =>
        { ...l, marked: false, live: if (l.id == place.login) false else l.live }),
      place' = { ...place, step: "Found" },
    } else all {
      secret' = place.login, replaced' = secret,
      logins' = logins.map(l =>
        if (ENDS_AT_WRITE and l.id != place.login) { ...l, live: false } else l),
      place' = { ...place, step: "Written" },
    },
    asked' = asked, reported' = reported, reports' = reports,
    gracePassed' = gracePassed, swept' = false,
    keepService, keepHosts,
  }

  /// The login written is marked as the one in the Secret, and no other is. Each other says which
  /// generation replaced it, and one whose replacement was reported already says when it ends.
  action mark = all {
    place.step == "Written",
    logins' = logins.map(l =>
      if (l.id == place.login) { ...l, marked: true }
      else {
        val timed = or { l.by > 0 and l.by <= reported, TIMES_ALL and reported > 0 }
        {
          ...l,
          marked: false,
          by: if (l.by == 0) place.gen else l.by,
          timer: if (timed and l.timer == "No" and not(PUTS_OFF))
            (if (gracePassed) "Passed" else "Running") else l.timer,
        }
      }),
    place' = { ...place, step: "Marked" },
    secret' = secret, replaced' = replaced, asked' = asked,
    keepReport, keepService, keepHosts,
  }

  /// The status: this generation is in place, as of now.
  action report = all {
    place.step.in(Set("Marked", "Found")),
    reported' = place.gen,
    reports' = reports.union(Set({ gen: place.gen, login: secret })),
    gracePassed' = false, swept' = false,
    place' = idle,
    logins' = logins, secret' = secret, replaced' = replaced, asked' = asked,
    keepService, keepHosts,
  }

  /// The provider stops and starts: its place in an attempt is gone.
  action restart = all {
    place.step != "Idle",
    place' = idle,
    logins' = logins, secret' = secret, replaced' = replaced, asked' = asked,
    keepReport, keepService, keepHosts,
  }

  action time = all {
    reported > 0, not(gracePassed),
    gracePassed' = true,
    reported' = reported, reports' = reports, swept' = swept,
    asked' = asked,
    keepProvider, keepService, keepHosts,
  }

  /// A grace after the report, every login but the one marked is ended. With none marked the provider
  /// was told "already there", does not know which the Secret holds, and ends nothing. Not while a
  /// generation is asked that is not reported: that attempt may have written and not said so.
  action sweep = all {
    place.step == "Idle", gracePassed, not(swept), reported == asked,
    logins.exists(l => l.marked and l.gen == reported),
    logins' = logins.map(l => if (l.marked) l else { ...l, live: false }),
    swept' = true,
    place' = place, secret' = secret, replaced' = replaced, asked' = asked,
    reported' = reported, reports' = reports, gracePassed' = gracePassed,
    keepService, keepHosts,
  }

  /// The time written on a login passes, whatever has been reported since.
  action timePassed = all {
    logins.exists(l => l.timer == "Running"),
    logins' = logins.map(l => if (l.timer == "Running") { ...l, timer: "Passed" } else l),
    place' = place, secret' = secret, replaced' = replaced, asked' = asked,
    keepReport, keepService, keepHosts,
  }

  /// A login whose own time has passed is ended, with another report's grace running or not.
  action endTimed = all {
    place.step == "Idle",
    logins.exists(l => l.live and l.timer == "Passed"),
    logins' = logins.map(l => if (l.timer == "Passed") { ...l, live: false } else l),
    place' = place, secret' = secret, replaced' = replaced, asked' = asked,
    keepReport, keepService, keepHosts,
  }

  /// The operator's pass: the pod template carries the generation in place, however late.
  action roll = all {
    reported > rolled,
    rolled' = reported,
    running' = running, startedEnded' = startedEnded,
    asked' = asked,
    keepProvider, keepReport, keepHosts,
  }

  /// An instance starts, for a rollout or for a reason of its own, with what the Secret holds.
  action start = all {
    rolled > 0, secret != 0,
    nondet i = Instances.oneOf()
    running' = running.set(i, secret),
    startedEnded' = or { startedEnded, not(isLive(secret)) },
    rolled' = rolled, asked' = asked,
    keepProvider, keepReport, keepHosts,
  }

  /// A request, the operator's or one written by hand, asks for a host's removal, or it expired.
  action removal = all {
    nondet purpose = Set("shared", "project", "restore", "rehearsal").oneOf()
    removed' = if (REMOVES_ANY or purpose == "rehearsal") removed.union(Set(purpose)) else removed,
    asked' = asked,
    keepProvider, keepReport, keepService,
  }

  action step = any {
    ask, make, write, mark, report, restart, time, sweep, timePassed, endTimed, roll, start, removal
  }

  /// No instance starts with a login that has been ended.
  /// Held by features/databases-managed/credential.feature, "issued again".
  val neverStartsEnded = not(startedEnded)
  /// Once the provider has acted on a grace that passed, only the login in the Secret is accepted.
  /// Held by ScriptedCloudProviderSuite, "ended once the grace has passed, across a restart".
  val replacedIsEnded = swept implies logins.forall(l => l.live implies l.id == secret or l.gen > reported)
  /// The login a report replaced is accepted until the grace has passed since that report.
  /// Held by features/databases-managed/credential.feature, "issued again".
  val worksThroughTheGrace =
    (reported > 0 and not(gracePassed) and replaced != 0) implies isLive(replaced)
  /// Before another generation is reported, every login whose replacement was reported already has its
  /// own time to end, which the new report does not move.
  /// Held by ScriptedCloudProviderSuite, "issued again inside the grace".
  val notPutOff = (place.step == "Marked") implies logins.forall(l =>
    (l.live and l.by > 0 and l.by <= reported) implies l.timer != "No")
  /// Two reports of one generation name one login.
  /// Held by ScriptedCloudProviderSuite, "a provider that stopped before it reported".
  val oneLoginPerGeneration = reports.forall(a => reports.forall(b => a.gen == b.gen implies a.login == b.login))
  /// No host is removed but a rehearsal's.
  /// Held by features/databases-managed/rehearsals.feature, "removes ... and no other".
  val onlyRehearsalsRemoved = removed.subseteq(Set("rehearsal"))
}

module asBuilt {
  import credential(NAMED_BY_GENERATION = false, ENDS_AT_WRITE = false, REMOVES_ANY = false, PUTS_OFF = false, TIMES_ALL = false).*
}

module namedByGeneration {
  import credential(NAMED_BY_GENERATION = true, ENDS_AT_WRITE = false, REMOVES_ANY = false, PUTS_OFF = false, TIMES_ALL = false).*
}

module endedAtTheWrite {
  import credential(NAMED_BY_GENERATION = false, ENDS_AT_WRITE = true, REMOVES_ANY = false, PUTS_OFF = false, TIMES_ALL = false).*
}

module removesWhatIsAsked {
  import credential(NAMED_BY_GENERATION = false, ENDS_AT_WRITE = false, REMOVES_ANY = true, PUTS_OFF = false, TIMES_ALL = false).*
}

module aReissuePutsItOff {
  import credential(NAMED_BY_GENERATION = false, ENDS_AT_WRITE = false, REMOVES_ANY = false, PUTS_OFF = true, TIMES_ALL = false).*
}

module timedByTheLastReport {
  import credential(NAMED_BY_GENERATION = false, ENDS_AT_WRITE = false, REMOVES_ANY = false, PUTS_OFF = false, TIMES_ALL = true).*
}
