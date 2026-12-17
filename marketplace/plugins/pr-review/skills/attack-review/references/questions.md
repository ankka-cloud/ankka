# Questions for any system

Ask these of a design or a change. Each is marked with the category of the
[OWASP Top 10:2025](https://top10.owasp.org/2025/) it serves; the table at the end goes the other
way, from each category to its questions. The wording is this project's own.

A question is known by its id. Ids are never reused or renumbered: a retired question keeps its id
with the word "retired", and a new one takes the next free number in its group.

Under each question is what a non-answer looks like, because that is what a review usually finds.

## CALLER: who is calling

Each of these is answered by tracing from the entry point to the side effect, as the skill's Step 2
says: a check counts only when it ties the thing to the verified caller, runs before the side
effect, and stands on every path to it. A caller gets past in one of three ways: across (another's
thing, CALLER-3 and CALLER-5), up (a higher role's action, CALLER-1, CALLER-6 and CALLER-7), or out
of order (a later step alone, LOGIC-2).

- **CALLER-1. For every new or changed entry point: who may call it, and what proves it?** `[A01]`
  Not an answer: the id is random, the path is unlisted, only our own front end calls it, it is on
  the internal network. With no access rule stated, what is the default, and is it "nobody"?
- **CALLER-2. Whose identity does it act with, and where did that come from?** `[A01, A07]`
  From the verified credential, at the component that verified it. Not from the body, a query
  parameter, a cookie the browser can edit, or a header a proxy forwards and a caller could set.
- **CALLER-3. Does it read, change or delete a record by an id the caller supplied?** `[A01]`
  Then it checks that this caller may touch that record, and answers "not yours" exactly as it
  answers "does not exist". A check on the collection is not a check on the record.
- **CALLER-4. Is it meant only for the system's own parts?** `[A01, A02]`
  Then name every proxy, gateway and prefix rule in front of it and show none forwards to it. A rule
  that forwards a whole prefix publishes every route under it, including the ones added later.
- **CALLER-5. Does it cross a tenant boundary (a customer, an organization, a project, an
  environment)?** `[A01, A06]`
  Then say which component holds the boundary, and show the tenant comes from the credential and
  not from the request. Ask what one tenant sees of another through a list, a count, a search, an
  error message, a timing, or a shared cache.
- **CALLER-6. Can a caller do more than the action it was allowed, by a sibling verb or a wider
  field?** `[A01]`
  A caller allowed to read who can also write. An update that takes the whole object, so a field
  the form never shows (a role, an owner, a price, a flag) is set by whoever sends it.
- **CALLER-7. Does it do something only some callers may: manage users or roles, change
  configuration, export, import, back up, act for someone else?** `[A01]`
  Then the role or capability is checked explicitly, before the action, by the code that performs
  it. "Signed in" is not a role. A route under an admin prefix, or one only the admin screen links
  to, is checked like any other.

## INPUT: what is sent

- **INPUT-1. For every value a caller supplies: what type, what range, what list, what length?**
  `[A05, A10]`
  What happens to a negative number, zero, a huge number, `NaN`, an infinity, an empty string, ten
  thousand characters, markup, the wrong type, an unknown member of the list, the field missing, the
  field twice? A range check written as two comparisons passes `NaN`. The check is at the server. A
  check in a form is a courtesy. A value a developer supplies in code, or a dependency returns, is
  asked the same.
- **INPUT-2. Could the server have looked this value up itself?** `[A01, A06]`
  A price, a currency, an owner, a country, a role. Then it should, and what the caller sent is at
  most compared with it.
- **INPUT-3. When this value is read again later, what does that reader do if it does not parse?**
  `[A10]`
  "Treat it as absent" turns an invalid limit into no limit. Validate where it enters, and make the
  later reader refuse what it cannot read.
- **INPUT-4. Does the value reach an interpreter: a query, a shell, a template, a path, a log line,
  a page, a regular expression, a deserializer?** `[A05, A08]`
  Then it is kept out of the instruction by construction (parameters, argument arrays, encoding for
  that exact destination), never by filtering. A name of a table, column, file or class cannot be
  escaped: it is chosen from a list.
- **INPUT-5. Does the code fetch a URL, redirect to one, or put one in a message someone will
  follow?** `[A01, A05]`
  Then the host is on a list and never comes from the request, a header included. A fetch refuses
  private, loopback and metadata addresses after resolving the name, not before.
- **INPUT-6. Does it take a file, or a name for one?** `[A05, A06]`
  The name, the declared type and the contents are all the caller's. Where is it stored, under what
  name, who can fetch it back, and is it ever executed, unpacked or rendered?
- **INPUT-7. Can a parameter widen what comes back: fields, expansions, a page size, a sort, a
  filter operator?** `[A01, A05]`
  Responses are built field by field. A proxy in front of someone else's API passes a fixed set of
  parameters, never the caller's query string.
- **INPUT-8. Is text a person typed shown to anyone else: an administrator, a support agent, an
  email, an export, a log viewer?** `[A05]`
  Then it is length-limited where it enters and encoded where it is shown, in every one of those
  places.

## ENFORCE: where it is enforced

- **ENFORCE-1. Is a restriction enforced in a different layer from the one that routes the
  request?** `[A01, A02]`
  An edge rule, a gateway policy, a proxy `location`. Then name what the next layer does to the
  path, and test the spellings it normalises: `;x`, `//`, another case, `%2F`, `%00`, a trailing `/`.
- **ENFORCE-2. Does it rely on a source address, a user agent, a hostname, or the caller being
  "inside"?** `[A01, A06]`
  It must still be safe when that is false. A block on an address buys hours and is not recorded as
  a fix.
- **ENFORCE-3. Does it add an exemption: a bypass, a skipped limit, a public path, a disabled
  check?** `[A02]`
  It names one path and one rule, says who asked for it, and cannot be reached by a caller who
  merely asserts they qualify.
- **ENFORCE-4. When the check itself cannot be made (the service it calls is down, slow, full, or
  answers nonsense), is the request refused?** `[A10]`
  A control that fails open can be switched off by whoever can make it fail. Find the timeout, the
  pool, the queue, and what each does when exhausted.
- **ENFORCE-5. Is the same rule written in two places?** `[A06]`
  Then the weaker copy is the rule. Name the one place it lives and what stops a second caller
  reaching the action without passing it.
- **ENFORCE-6. What does a refusal teach?** `[A06]`
  A refusal that names the rule it met, the threshold, or which of several checks said no is an
  answer a caller can tune against, one try at a time. Say what the caller is told, how many tries
  they get, and whether the detail is needed by anyone but an attacker.

## IDENTITY: sign-in, sessions and tokens

- **IDENTITY-1. Does it touch the identity provider's configuration: a client, a realm, a mapper,
  a flow, a redirect?** `[A07, A02]`
  Redirect targets are exact, with no wildcard. No flow or client exists that nothing uses. No claim
  that grants access is set by a client or mapper alone. And the change reaches environments that
  already exist, not only ones created afresh.
- **IDENTITY-2. Does it add a way to get a session or a token: a grant, a client, a link, a route
  that sets a password, an impersonation?** `[A07]`
  Every way in asks for everything the front door asks for. A side door that takes less undoes the
  second factor for everyone.
- **IDENTITY-3. Does it verify a token?** `[A07, A04]`
  Signature, issuer, audience, expiry, and the algorithm it expects. A token meant for one service
  is refused by another.
- **IDENTITY-4. Does it change what an account may do, or suspend, close or remove one?** `[A07, A01]`
  Then every credential that account holds stops working: the session, the refresh token, the API
  key, the token already issued, and the sign-in at the identity provider itself.
- **IDENTITY-5. Does it add a secret someone must present: a reset link, a verification code, an
  invitation, an API key?** `[A07, A04]`
  Random from a cryptographic source, stored hashed, single-use, expiring, limited per account and
  per address, and compared in constant time. A recovery that cannot tell the owner is not offered.
- **IDENTITY-6. Does any answer differ between "no such account" and "wrong secret"?** `[A07]`
  In the message, the status, or the time it takes.
- **IDENTITY-7. Can a person be brought to approve something for someone else?** `[A07, A06]`
  A device code, a consent screen, a magic link started by another party. The page says what is
  being approved and for whom, the code is short-lived, and such approvals are visible afterwards.

## SECRET: secrets, keys and what is copied

- **SECRET-1. Does it add a secret?** `[A02, A04]`
  No default in code, a chart or an example that would work. A different value per environment. The
  service refuses to start without it, and refuses a known development value outside development.
  There is a way to change it without downtime.
- **SECRET-2. Does a credential, a token or personal data land somewhere that is copied?** `[A04, A09]`
  Stored state, an event that is never deleted, a configuration map, a log line, a trace attribute,
  a metric label, a URL, an error message, a browser bundle, a snapshot, a backup, a test fixture.
- **SECRET-3. What can this credential do, and is that the least the work needs?** `[A01, A02]`
  A token wider than the operation. A static key where a short-lived or federated identity exists.
- **SECRET-4. Does it use cryptography?** `[A04]`
  A maintained library and a standard construction. No home-made scheme, no MD5 or SHA-1 for
  security, no ECB, no reused nonce, no general-purpose random for tokens, ids, salts or keys.
  Passwords go through a password hash. A UUID is an identifier, not a secret.
- **SECRET-5. Is anything sensitive sent or stored in clear, or cached where it should not be?** `[A04]`
  Every hop, including the ones "inside". A response carrying personal data and a cache in front.
- **SECRET-6. Does it keep something it does not need?** `[A04, A06]`
  Data that is not held cannot leak and need not be erased.

## SUPPLY: what is built in and how it is built

- **SUPPLY-1. Does it add or upgrade a dependency, an image, an action, a plugin or a tool?** `[A03]`
  Why this one, who maintains it, what does its install or build step run, what came with it
  transitively, and is the name the real one? Pinned by version and by digest or lockfile.
- **SUPPLY-2. Does it add or expose a third-party component or service?** `[A03, A02]`
  Who owns patching it and hears of its advisories. What it can reach from where it runs. Whether it
  has its own login, and whether that login is now on the internet.
- **SUPPLY-3. Does it change the build, the pipeline or the release: a workflow, a script, a
  permission, a secret the pipeline holds?** `[A03, A08]`
  Read as code with production access. What can a pull request from outside make it run, and with
  which credentials? Can anything now publish that could not before?
- **SUPPLY-4. Does it load code or data at run time and trust it: a script from another origin, an
  update, a plugin, a serialized object, a model file?** `[A08]`
  Then its origin and integrity are verified before use, and what cannot be verified is not loaded.
- **SUPPLY-5. Does a browser bundle, a client or a public document now name a route, a host, a key
  or a flag that was not public before?** `[A02]`
  Assume it is read. Nothing there grants more than an anonymous visitor has.

## CONFIG: configuration and exposure

- **CONFIG-1. Does it change a default, or add a setting?** `[A02]`
  The default is the safe one. A value nobody set does not open anything. An unknown value stops
  the start, never falls back to "off".
- **CONFIG-2. Does it make something reachable that was not: a port, a hostname, a debug, metrics,
  schema or documentation route, a sample, an admin panel?** `[A02]`
  Each public name has a reason to be public. Unknown paths answer "not found", not the application.
- **CONFIG-3. What does a failure tell the caller?** `[A02, A10]`
  No stack trace, query, internal address, version, or the fact that a particular record exists.
  The detail is in the server's log, with an id the caller is given.
- **CONFIG-4. Do environments differ in a way that matters here?** `[A02]`
  A control present in production and absent where it is tested is untested. Production data, keys
  or endpoints carried into a lower environment by a copy.
- **CONFIG-5. Does an error carry someone else's words?** `[A02, A10]`
  A dependency's response body, an upstream's message, an exception's own text, a configured
  address, passed on to the caller or written into a record that is kept. The other party chooses
  those words, and may quote the request, the credential's name, or its own internals. The caller
  is told what this system decided, in this system's words.

## FAIL: when something goes wrong

- **FAIL-1. Can a caller's input produce a server error?** `[A10]`
  A 500 from caller input is a case nobody decided. Find the missing parameter, the null, the
  overflow, the conversion that wraps.
- **FAIL-2. If it fails halfway, what is left?** `[A10, A08]`
  Money moved and not recorded, a record created and not owned, a lock held, a credential issued for
  an account that was not created. The whole change is undone, or the half-state is safe. A check
  that runs after the action and then fails: is the action taken again when the work is retried?
- **FAIL-3. Can two requests race?** `[A06, A10]`
  A check, then an act, with another write between them. A limit read, then spent twice. A write
  that relies on an earlier read records what it relied on and is refused when that has changed.
- **FAIL-4. Is a retry, a redelivery or a replay safe?** `[A06, A08]`
  The second delivery of a callback, a webhook, a command or a signed request changes nothing, and a
  captured one cannot be sent again later.
- **FAIL-5. What bounds what a dependency sends back, and how hard this system tries?** `[A10]`
  The size of a response read whole. The number of attempts. The pace of retries when the other
  side dictates it: "retry after zero" is a loop. What is sent again on each attempt, and what each
  attempt costs.

## LOGIC: what the business depends on

- **LOGIC-1. What must never happen here, and what stops it?** `[A06]`
  Name the rule in a sentence (never below zero, never twice, never before approval) and the one
  place that enforces it. A rule enforced only by the order of screens is not enforced.
- **LOGIC-2. Can the steps be taken out of order, skipped, or repeated?** `[A06]`
  The last step called alone. The first called a hundred times. A state the screens never reach,
  reached by its route. Walk forward through the steps: every one that changes something confirms,
  before it does, the state the step before must have left (a status, a stage, a single-use token),
  not only the first.
- **LOGIC-3. Is there a misuse case for each use case, and a test for it?** `[A06]`
  For a design: the scenario in which someone uses the feature as written to get what they should
  not. For a diff: the test that fails if the control is removed.
- **LOGIC-4. Can a protection be loosened as easily as tightened?** `[A06]`
  A person can tighten a limit on themselves at once and loosen it only by the slow path. A
  privilege is taken away faster than it is given.

## VOLUME: what a lot of it costs

- **VOLUME-1. What does a burst look like: a thousand calls from one address, and one from each of
  a thousand?** `[A10, A06]`
  A limit per address does nothing against the second. A lockout per account is not a rate limit;
  both are needed. Name the limit, where it lives, and whether another instance shares it.
- **VOLUME-2. Does each call cost money or a scarce thing: a message sent, a lookup bought, a model
  call, a payment attempt, a slot, a connection?** `[A06, A10]`
  Then there is a ceiling per caller and one for the whole, and someone is told when it is reached.
- **VOLUME-3. Can an anonymous or newly registered caller create something permanent?** `[A06]`
  A record that cannot be deleted, a name that is taken for good, an entry in a queue a person must
  clear. It needs a reason, a limit, and a way to deal with a thousand of them at once.
- **VOLUME-4. Can one request be made arbitrarily expensive?** `[A10]`
  An unbounded list, a deep or huge body, a pattern that backtracks, a wildcard search, an export of
  everything, a decompression.
- **VOLUME-5. Can a form meant for a person be posted by a script that never opened the page?** `[A07, A06]`
  The proof that a person or a browser was there is checked by the service, not by the site in
  front of it.

## NOTICE: knowing it happened

- **NOTICE-1. If someone abused this tomorrow, which record would show it?** `[A09]`
  Sign-in, refusal, validation failure, a credential created, a privilege changed, each with who,
  from where and to what. Written so it cannot be edited by the party it describes.
- **NOTICE-2. Would anything alert, and whom?** `[A09]`
  A signal nobody watches is read after the fact. An alert that only emails is one.
- **NOTICE-3. Can a caller write to that record: forge a line, flood it, or put a secret in it?** `[A09, A05]`
  Caller text is encoded or structured, bounded in volume, and never a metric label.
- **NOTICE-4. Does a refusal look, in the records, different from a failure?** `[A09, A10]`
  A control that is being probed and a dependency that is down must not be the same line.

## From each OWASP category to its questions

| OWASP Top 10:2025 | Questions |
|---|---|
| A01 Broken Access Control | CALLER-1 to 7, INPUT-2, INPUT-5, INPUT-7, ENFORCE-1, ENFORCE-2, IDENTITY-4, SECRET-3 |
| A02 Security Misconfiguration | CONFIG-1 to 5, ENFORCE-1, ENFORCE-3, CALLER-4, IDENTITY-1, SECRET-1, SECRET-3, SUPPLY-2, SUPPLY-5 |
| A03 Software Supply Chain Failures | SUPPLY-1, SUPPLY-2, SUPPLY-3 |
| A04 Cryptographic Failures | SECRET-1, SECRET-2, SECRET-4, SECRET-5, SECRET-6, IDENTITY-3, IDENTITY-5 |
| A05 Injection | INPUT-1, INPUT-4 to 8, NOTICE-3 |
| A06 Insecure Design | LOGIC-1 to 4, ENFORCE-2, ENFORCE-5, ENFORCE-6, FAIL-3, FAIL-4, VOLUME-1 to 3, VOLUME-5, CALLER-5, INPUT-2, INPUT-6, IDENTITY-7, SECRET-6 |
| A07 Authentication Failures | IDENTITY-1 to 7, CALLER-2, VOLUME-5 |
| A08 Software or Data Integrity Failures | SUPPLY-3, SUPPLY-4, INPUT-4, FAIL-2, FAIL-4 |
| A09 Security Logging and Alerting Failures | NOTICE-1 to 4, SECRET-2 |
| A10 Mishandling of Exceptional Conditions | FAIL-1 to 3, FAIL-5, ENFORCE-4, INPUT-1, INPUT-3, CONFIG-3, CONFIG-5, VOLUME-1, VOLUME-2, VOLUME-4, NOTICE-4 |

## What a review of one change cannot answer

Some of what the Top 10 asks is a standing practice, not a property of a change: an inventory of
every component and its advisories, signed builds and provenance, identical hardening across
environments, an incident response plan, a programme of threat modelling, a plan for post-quantum
cryptography. A review notes where a change shows one is missing, under "Notes", and does not hold
the change to it. Where a repository has decided one of these, its playbook says so.
