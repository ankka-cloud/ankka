---
name: attack-review
description: Review a design, spec, plan, diff, branch or pull request the way someone trying to break it would — who may call each new route and what proves it, what happens to every value a caller supplies, where each restriction is enforced, what a burst costs, and what would show the abuse afterwards. Covers the OWASP Top 10:2025 for any system, and the OWASP Top 10 for LLM Applications 2025 whenever the change touches an agent, a prompt, a tool a model can call, a guardrail, a judgment, memory or retrieval, a model provider or an MCP server. Reads the repository's own attack playbook first, when it has one. Use when asked for a security review, a threat review or "what could go wrong" of a change or a proposal; before merging anything that adds or changes a route, an access rule, a credential, a caller-supplied field, a dependency, or anything a model reads or does; and during spec and plan work, before the code exists. Not a replacement for pr-review, and not a penetration test.
---

# Reviewing a change as an attacker would

`pr-review` asks whether a change makes the codebase better. This asks one narrower thing: what can
someone who means harm do with it. It works on a design as well as on a diff, because a hole found
in a plan costs a paragraph and a hole found in production costs an incident.

It is a list of questions, not a list of rules. Every question is answered from the source or the
design, with the place it was answered from. A question the change cannot answer is the finding.

Report what this change does. Never report what security in general requires.

## Before you start

1. **Establish what is under review.** A diff (`git diff <base>...HEAD`, `gh pr diff <n>`, the
   working tree), a design (a spec, a plan, a contract, a decision record), or a feature that is
   already merged and has no diff to show. For a design, the questions are asked of what it
   proposes; what it does not say is a question for its author, not a finding against it. For a
   merged feature, name its files at the start (its spec, its own source, the places that wire it
   in) and treat those as the change. Code written later that calls into it is "Found nearby",
   unless the feature's own design promised the behaviour that code relies on.
2. **Read the repository's attack playbook, in full, when it has one.** Look, in this order:
   - a `## attack-review` section in a `REVIEW.md` at the root, whose `- playbook: <path>` line names it;
   - `docs/security/attack-playbook.md`;
   - `.claude/attack-playbook.md`.

   A playbook is the repository's own knowledge: who its attackers start as, where in its tree each
   question is answered, the questions only it needs, and what has been tried against it. It
   overrules this skill where they disagree, and its questions are asked beside the ones here. Do
   not work from memory of it; it changes when something new is seen. With no playbook, say so in
   the report and go on with the questions here.
3. **Read the repository's rules** that cover the files in the change: `CLAUDE.md`, the
   `.claude/rules/*.md` whose `paths:` match, a `SECURITY.md` (its scope says what the project
   itself counts as a vulnerability), and a limitations page (a control the project says it does
   not have is not one the change may lean on).
4. **Read the code around the change**, not only the changed lines. Most holes are in what a route
   does not check, which a diff does not show.

## Step 1: what does the change touch

Sort the change by what it touches. Each row names groups of questions in
`references/questions.md`; open that file and read the groups the change reaches. Skip the groups
it does not, and say in the report which were skipped.

| The change… | Groups |
|---|---|
| Adds or changes anything that answers a caller: a route, an RPC, a tool, a socket, a command another service can send | CALLER, INPUT, VOLUME, NOTICE |
| Accepts a new field, parameter, header, file or message from a caller | INPUT, FAIL |
| Reads, changes or deletes a record by an id the caller supplies | CALLER |
| Fetches a URL, redirects, or builds a link someone will follow | INPUT |
| Touches a proxy, gateway, ingress, firewall, network policy or any rule in front of the code | ENFORCE, CONFIG |
| Touches sign-in, sessions, tokens, account recovery, or the identity provider's configuration | IDENTITY, VOLUME |
| Changes what an account can do, or suspends, closes or removes one | IDENTITY, CALLER |
| Adds, reads, stores, logs or moves a secret, a key, a token or personal data | SECRET |
| Adds or upgrades a dependency, an image, an action, a build step or a third-party service | SUPPLY |
| Changes configuration, a default, an error response, or what is public | CONFIG, FAIL |
| Creates something that stays: a record that cannot be deleted, a job, a queue entry, a charge | VOLUME, LOGIC |
| Adds a rule the business depends on: a limit, an order of steps, a price, a state that must not be skipped | LOGIC |
| Crosses a boundary between tenants, projects, organizations or environments | CALLER, ENFORCE |
| **Touches anything a model reads, decides or does** | every group of `references/llm-questions.md`, and the rows above for the routes and fields around it |

**A change with no entry point of its own** (a library, an SDK, a component someone else mounts
behind their route) has no caller to trace from: the route is the developer's who uses it. Ask
CALLER, INPUT and VOLUME of what the change does by default and of what it lets that developer
leave unsaid: a default that admits, a size nobody has to bound, a limit that is absent unless
asked for. Say "no entry point in this change" in the report, and name the groups asked of
defaults only.

**The last row decides whether the second list is read at all.** Read `references/llm-questions.md`
when the change, or the code it calls, does any of these:

- declares or changes an agent, an autonomous agent, a blueprint or a multi-agent workflow;
- writes or changes a system prompt, instructions, or what is put into a model's context;
- gives a model a tool, changes what a tool does, or serves the system's own operations as tools
  (an MCP endpoint), or consumes someone else's (an MCP client);
- adds or changes a guardrail, a judgment, a classifier or any place where a model's answer decides
  what happens next;
- reads or writes session memory, summaries, embeddings, or documents retrieved for a model;
- adds or changes a model provider, a model name, or where model calls are sent.

When none applies, say "no model in this change" in the report and leave that list unread. When
unsure (a handler that calls a component you have not opened), open the component and find out.

## Step 2: answer each question from the source

For each question that applies, find the answer and cite `file:line`, or the section of the design.
"It probably checks" is not an answer. The playbook says where in this repository each kind of
answer lives; without one, find:

- **where a caller is admitted**: the directive, annotation, middleware, ACL or policy on the route,
  and the default when none is stated;
- **where the side effect is**: the first line that reads or changes something worth protecting,
  which is rarely in the route itself;
- **where the caller's identity comes from**, and whether anything the caller sends can replace it;
- **what stands in front of the code** (every proxy, gateway and rule), and what each forwards;
- **where each caller-supplied value is parsed**, and every later place it is read;
- **what is permanent**: an append-only journal, an audit table, a ledger, a message already sent;
- **where secrets come from**, and what the code does when one is missing or is a development value;
- **what a model in the change can read, and what it can do** through its tools.

### Trace from the entry to the side effect

An access question (any of CALLER, and LOGIC-2) is answered by a trace, not by finding a check
somewhere. Start at the entry point and follow the code to the **side effect**: the read or the
change of something a caller should not always reach. A record of a person or a tenant, a file, a
configuration, a role, money, a message sent, a model call made. The path is **guarded** when a
sufficient check stands before the side effect on every way to it, and **open** when any way reaches
the side effect first. A check is sufficient when it:

- ties the thing acted on to the verified caller (the owner, the tenant, the role), not merely
  confirms that someone is signed in;
- runs before the side effect. A check after the write protects nothing, and a check that only
  hides a button, a link or a field in a client is not a check;
- is on every path: each branch, each sibling route, each other caller of the same function, the
  bulk form, the export, the background job that does the same thing;
- is made by this code. A framework default nobody configured, a comment, or a document that says
  the check exists is not evidence of one.

There are three ways to fail it, and each is traced on its own:

| Kind | The caller reaches | Trace | Questions |
|---|---|---|---|
| Across | another caller's or tenant's thing, at their own level | from the entry to the side effect, looking for the tie to the caller | CALLER-3, CALLER-5 |
| Up | what only a higher role may do | from the entry to the side effect, looking for the role or capability | CALLER-1, CALLER-6, CALLER-7 |
| Out of order | a later step without the earlier ones | forward through the steps, looking for each one confirming the state the one before left | LOGIC-2 |

Follow the thing as well as the route: a private record reached through a public one that refers to
it, a cache, a search index, a notification, a log that several callers can read. Stop a trace only
at a sufficient check or at the side effect, never at the first middleware that looks like one.

**A control is traced the same way.** For anything that is meant to stop something (a guardrail, a
validation, a limit, a model-made check; ENFORCE-4, CONTROL-1 to 5, PROVIDER-4), start where the
thing to be stopped enters and follow it to the action, through the check and through every way the
check can end: it allowed, it refused, it could not be made, it answered something unreadable. The
control holds when every ending but "allowed" stops the action, and when nothing reaches the action
without passing it.

Write the verdict for every trace, access or control, guarded ones included; they are the "checked
and found sound" list. When two questions get the same answer, answer once and cite both ids.

## Step 3: try to break it, on paper

For each route, field, tool or prompt in the change, write down the two or three requests someone
would actually send. From the playbook's own tables when it has them; otherwise:

- the same call with no credential; with a lower-privileged one; with another tenant's; with another
  person's id in the path or body;
- the field as a negative number, zero, a huge number, an empty string, ten thousand characters,
  markup, a value not on the list, the wrong type, absent, present twice;
- the path spelled another way (`;x`, `//`, another case, `%2F`, `%00`, a trailing `/`) wherever a
  rule in another layer guards it;
- a thousand of the call from one address, and one from each of a thousand;
- two of the call at once, timed so one writes between the other's read and its write;
- the steps in another order, or the last one alone;
- for a model: the instruction placed where the model will read it as data (a document, a tool
  result, a field of a record, a file name), asking for the most damaging thing its tools allow;
- for anything the change calls (a provider, another service, a store), that party misbehaving:
  down; slow; a refusal with a body; a refusal that says "retry at once"; a redirect; a body that is
  not what was asked for; a field missing, extra, or of another kind; a value off the scale, `NaN`
  or infinite; a response of enormous size; the right answer to a different question.

These are working notes. What the code does with each ends up in the report: a finding when it is
accepted and should not be, an entry under "checked and found sound" when it is refused. When the
source cannot settle it, say so and name the test that would. Run a request only when the user asks
and only against a local or test environment that is theirs. Never against production, and never
against anything that belongs to someone else.

## Step 4: report

Lead with the verdict, then the findings, most serious first.

```markdown
# Attack review: <what was reviewed>

Against <the playbook's path, or "no playbook; the general questions">, on <range or document>, <date>.

**Verdict:** <blocks merge | fix before release | nothing blocks>, in one sentence.
**Touched:** the groups read. **Not touched:** the groups skipped, each with why.
**Model:** the LLM groups read, or "no model in this change".

## Blocks merge
- **What:** one sentence a non-specialist can follow.
  **Where:** `file:line`, or the design's section.
  **Question:** the id it fails (`CALLER-3`), and the playbook entry when one matches.
  **Starts as:** what the attacker must already be or hold. **Gains:** what they have afterwards
  that they did not have before.
  **Proof:** read | tested | exploited, with the path, the test or the request.
  **Condition:** what must also be true that the repository cannot show, and how to settle it.
  Leave it out when there is none.
  **Request that shows it:** the concrete call, for this system only. Leave it out when there is none.
  **Fix:** the smallest change that closes it, and the existing pattern to copy.

## Fix before release
## Notes
## Found nearby

## Checked and found sound
## Not checked
```

Three levels, and no others:

- **Blocks merge:** someone outside, or someone inside with less than this needs, can read, change,
  create, spend or cause something they should not.
- **Fix before release:** it needs a further condition: a leaked id, a second hole, an insider, a
  deployed value the repository cannot show.
- **Note:** nothing exploitable. A detection gap, or a question the design does not answer.

**The level is bounded by what the attacker gains over where they started.** Compare "Starts as"
with "Gains", and rate the difference, never the technique:

- Nothing new: the attacker ends with what their starting position already allowed, by this route
  or a legitimate one. A **note**, whatever the defect is called.
- The starting position is one that already grants the outcome some other way (a shell on the
  host, an administrator's session, the database's own credential). A **note**.
- The input the hole needs has no shown path from anything a caller controls. A **note**, and a
  question naming the path that would change it.
- A flaw in a dependency with no shown path from this system's input to the flawed code. A **note**.
- It needs a condition the repository cannot show (below). At most **fix before release**.
- A starting position anyone can have (nobody, a self-registered account) and a gain that crosses a
  boundary the playbook names. **Blocks merge**; this is what the level is for.

For a model, a boundary is also any control the system itself declares: a guardrail got round, an
approval skipped, a budget or a step limit exceeded, a tool acting with authority the caller lacks,
one caller's conversation read by another. Spending someone else's money is a gain.

**Every finding says how far it was proven**, and no further than it was:

- **read**: traced in the source. The path from the entry to the side effect is cited step by
  step, and no step is assumed.
- **tested**: a test, or a request to a local instance, shows it. Name the test or give the request.
- **exploited**: demonstrated against a running test environment, with what was sent and what came
  back. Only when the user asked for requests to be run (Step 3).

**The path and the condition are two things, and each has its own rule.**

- **The path** is this system's own code, from the entry to the side effect. Every step of it is
  in the repository and can be read. When a step was not read (a check upstream that might exist,
  a branch not followed, a caller not opened), there is no finding yet: it is a **question**, with
  what would settle it, and its proof is not "read".
- **A condition** is something outside the repository that must also be true for the harm to
  follow: a value set at deployment, what a third party's service returns, a second hole, an
  insider. The path can be fully read and the condition still unknown. That is a **finding**, proof
  "read", with the condition stated, and its level is:
  - **fix before release** when the condition is one an ordinary deployment could meet, or one the
    design merely hopes is false;
  - a **note** when it needs something unusual, or contradicts what the third party documents;
  - never **blocks merge**, until the condition is shown to hold.

When unsure between two levels, take the lower. A finding given from a tool's report (a scanner's
or a penetration test's output, a SARIF file) carries the proof that tool recorded, and is traced
here before it is given a level. A repository's playbook may say which proof its merges require.

For a design, the proof is always "read", of the design; read "blocks merge" as "do not build it
this way". For a change already merged, read
it as "fix now".

Always end with the two lists: what was checked and found sound, and what was not checked and why.
A review that names only problems cannot be told apart from one that looked at nothing else.

**Where the report goes.** Printed, unless a place is given. In a spec-kit feature it is
`attack-review.md` in the feature directory; when `pr-review` asked for it, its findings go into
that review's report under their own heading, blocks-merge findings as blocking.

## Rules

- **Findings are about this change**, including what it leaves behind: when it moves callers to a
  safer route and the old route still answers, the old route is a finding. Any other hole seen on
  the way is reported under "Found nearby", with the same detail, and blocks nothing.
- **Do not soften a finding** because the id is random, the path is unlisted, the caller is "inside",
  or the front end would never send that value. Each of those has been somebody's whole defence.
- **Do not invent a finding to have one.** "Nothing found in CALLER and INPUT; SUPPLY, IDENTITY and
  the model groups not touched" is a complete review.
- **Cite ids, never numbers.** A question is known by its id (`INPUT-4`, `TOOL-2`) in every report,
  spec and task. Ids are never reused or renumbered: a retired question keeps its id with the word
  "retired", and a new one takes the next free number in its group.
- **A technique the playbook does not list** is said in the report, so the playbook gains a row.
- **This skill reviews.** It does not edit the code under review unless asked.

## A repository's playbook

A repository that wants this review to know it writes one file, in whatever order suits it:

- **Who attacks, starting as what**: nobody, a signed-up user, a paying tenant, a service inside,
  a holder of one leaked credential.
- **Where to look**: for each group here, the files and the patterns where this repository answers
  it, and the pattern to copy for a fix.
- **Its own questions**, with ids under a prefix of its own, for what no general list knows: its
  tenancy boundary, its money, its permanent records.
- **What has been tried**: what was sent, what it got, and the check that follows. This is the part
  that makes a review specific, and it is only as public as the repository is: a public repository
  lists what is fixed and published, never what is still open.

And, in `REVIEW.md`, when the file is not at one of the two default paths:

```markdown
## attack-review
- playbook: path/to/the-playbook.md
```

## References

- `references/questions.md`: the questions for any system, by group, each marked with the category
  of the OWASP Top 10:2025 it serves, and the table from each category back to its questions.
- `references/llm-questions.md`: the questions for anything a model reads, decides or does, each
  marked with its entry in the OWASP Top 10 for LLM Applications 2025, and the table back.

The questions are this project's own wording. The categories they are sorted under are OWASP's: the
OWASP Top 10:2025 (<https://top10.owasp.org/2025/>, CC BY 3.0) and the OWASP Top 10 for LLM
Applications 2025 (<https://genai.owasp.org/>, CC BY-SA 4.0). Read those for the reasoning, the
attack scenarios and the full mitigations; nothing here reproduces them.
