---
title: Acting for people
description: How an installation and its organizations decide whether services may act for people — the settings, who may be asked, refusing it, what a person sees and ends, and what is recorded.
kind: guide
related: [build/acting-for-a-person.md, platform/identity.md, platform/organizations.md, platform/cross-project-access.md, concepts/tenancy-and-access.md]
---

# Acting for people

A service can act for a person who gives it **leave**: for a while it reads what that person may read, as them, or
changes something for them at the services the leave names.
How a service asks and what a route sees is in [Acting for a person](../build/acting-for-a-person.md). This page is
for the people who decide whether it happens: a person who is asked, an owner of an organization, and an
installation's operator.

## Answer a service that asks

A service that asks for leave shows a code, such as `BCDF-GHJK`, and the address of a page in the console when the
installation has one. The page asks you to sign in, then says which service asks, of which project and organization, what for,
which organizations it would reach and until when. Give it or decline it there, or from a terminal:

```bash
ankka leaves give BCDF-GHJK        # shows what is asked, then asks you
ankka leaves decline BCDF-GHJK
```

A code is open for ten minutes and is answered once. You can give leave to a service of an organization you are a
member of, or to one the installation's operator has named as the installation's own. A
[member of named projects](organizations.md#members-of-named-projects) can give it only to services of those projects. Any other code reads as one
that was never issued, so a service you have nothing to do with learns nothing by showing you one. Only a person
gives a leave: a deploy token and a registered machine are refused.

A read-only leave gives the service:

- what you may read, on the control plane and at the services that admit you, in the organizations it names or in
  all of yours;
- nothing that changes anything on the control plane, and at a service only the routes that read;
- none of your standing as a platform administrator, if you are one.

```bash
ankka leaves list                  # those standing, and those that ended in the last ninety days
ankka leaves reads <leave>         # what the service has read on the control plane under it
ankka leaves changes <leave>       # what each named service answered and refused under it
ankka leaves end <leave>
```

### When the service asks to change something

A service may ask for a leave that **allows changes** instead. The console shows it under a heading of its own, and the
command line on a line for each service: `allows:  changes at orders of shop`. Read the names: giving it lets the service
do there, as you, what you may do there. It gives:

- at each service named, the routes whose authors opened them to a change made for a person, and those that only read.
  You need not be a member of the organization that service belongs to;
- nothing at any other service, and nothing of the control plane, reading included;
- an hour at most, unless the installation's operator set another bound.

`ankka leaves changes` and the console show how often each named service answered a change under the leave, and how often it
refused one, some ten seconds behind. What was changed is in that service's own records, with your name and the acting service's.

A leave belongs to the service, not to the code it runs. Whoever can deploy to the service's project can change what
it does with the leaves it holds, so give one only where you trust those people too.

An ended leave cannot be used to take a token. A token already taken is refused by the control plane within seconds, and by
a service at the end of its life, at most six minutes later, or two for a leave that allows changes. The console lists and ends leaves too.

## How a leave ends

| It ends | When |
|---|---|
| by the person | they end it |
| by the service | it says its work is done |
| at its bound | the time it was given for has passed |
| with its service | the service is deleted, or it no longer declares that it acts for people |
| by a refusal | the installation, or the organization the service belongs to, comes to refuse acting for people, or leaves that allow changes when it is one |

An ended leave is never brought back: the service asks again.

### When somebody leaves

A leave does not end when the person's account is disabled in the identity provider: tokens under it are signed without
asking there, so services still act for them until the leave's bound. Remove the person from their organizations as well.
From then on a token under their leave opens nothing of those organizations on the control plane. A service that admits
people by itself, and not by membership, goes on admitting them until the leave ends.

## Refuse it for an organization

An organization admits acting for people until an owner refuses it:

```bash
ankka organizations acting refuse acme
ankka organizations acting admit acme
```

From then on, nothing of the organization is opened by a token under a leave: not its projects on the control plane,
and not a route of its services, which refuse within two minutes and without restarting. The leaves held by the
organization's own services end, and its services can ask for no more. A person's own token is not affected, and
neither is their leave's reach into other organizations. The organization's history records who refused it and when.

### Refuse only the leaves that allow changes

An owner can refuse those and keep the read-only ones:

```bash
ankka organizations acting refuse acme --changes
ankka organizations acting admit acme --changes
```

From then on a leave that allows changes opens no route of the organization's services, within two minutes and without
restarting, whoever gave it and whichever organization the acting service belongs to. The leaves that allow changes held
by the organization's own services end, and its services can ask for no more. Read-only leaves go on as before. While
acting for people is refused altogether, leaves that allow changes are refused with it, whatever this says.

## The installation's settings

Six values, on the control plane:

| Variable | From `ankka-platform` | Default | Meaning |
|---|---|---|---|
| `ANKKA_ACTING_FOR_PEOPLE` | `actingForPeople` | `admitted` | `refused` refuses it for the whole installation: a descriptor that declares `actsForPeople` is refused, naming the setting, and every leave ends. |
| `ANKKA_LEAVE_BOUND` | `leaveBound` | `8h` | The longest a leave may last, from `5m` to `24h`. |
| `ANKKA_CHANGING_FOR_PEOPLE` | `changingForPeople` | `admitted` | `refused` refuses leaves that allow changes for the whole installation, and ends those standing. Read-only leaves go on. |
| `ANKKA_CHANGE_LEAVE_BOUND` | `changeLeaveBound` | `1h` | The longest a leave that allows changes may last, from `1m` and never longer than the bound on a leave. |
| `ANKKA_ACTING_OWN_SERVICES` | `actingOwnServices` | none | The installation's own services, as `project/service`, separated by commas. Anyone signed in may give one leave, a member of its organization or not. |
| `ANKKA_CONSOLE_URL` | set with the console | none | Where the page that answers a code is. Without it a service is given a code and no address, and people answer with the CLI. |

A value outside these stops the control plane from starting. `GET /installation` reports whether acting for people is
admitted, whether leaves that allow changes are, and both bounds.

Name a service as the installation's own only when every person of every organization may trust it with what they can read.
Create its project first: the name is what is trusted, and whoever creates a project of that name owns it.

## Limits

| What | Limit | Past it |
|---|---|---|
| Codes one person enters | 20 a minute | refused, `429` |
| Codes entered from one client address | 120 a minute, at the gateway | refused, `429` |
| Leaves one service asks for | 30 a minute, on each control plane instance | refused, `429` |
| Organizations one leave names | 100, each by its id | refused, `400` |
| Services one leave that allows changes names | 10, and at least one | refused, `400` |
| Different things listed in one leave's read counts | 1,000 | counted together as `other` |

## What is recorded

- A leave of either kind changes nothing on the control plane, so no history gains an entry made under one. An entry recorded because
  of a request made for a person names the acting service, its leave and its reference beside the person.
- For each leave, the control plane counts what was read, answered and refused apart, by route and by what was read.
  The person and the service can both see the counts, which are kept as long as the leave is listed.
- For a leave that allows changes, each service it names reports how often it answered a change under it and how often it
  refused one, every ten seconds. An instance that stops without warning loses what it had not reported.
- What a service read of another service is not counted by the control plane. Its [traces](../operate/telemetry.md) name the acting
  service and the leave.

## What the platform has to hold

A token under a leave is signed with the keys machine tokens are signed with, and every service reads them already.
Nothing is made in the identity provider, for the installation or for a service.
