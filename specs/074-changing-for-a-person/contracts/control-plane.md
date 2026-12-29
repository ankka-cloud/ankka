# Contract: the control plane's routes, settings, command line and console

Additions to `specs/073-acting-for-a-person/contracts/control-plane.md`.

## `/leaves`

| Route | Caller | Change |
|---|---|---|
| `POST /leaves` | service | body gains `services?: [{project, name}]`; `allows` may be `change`. New refusals: 400 `a leave that allows changes names the services it allows them at`; 400 `a leave names at most 10 services`; 400 `a leave that allows changes states no reach`; 400 `a read-only leave names no service`; 400 `a leave cannot name the control plane`; 400 `a leave that allows changes lasts at most <bound>`; 400 `a leave allows 'read' or 'change'`; 403 naming `ANKKA_CHANGING_FOR_PEOPLE`; 403 `organization '<id>' refuses leaves that allow changes`. The answer never says whether a named service exists |
| `GET /leaves/requests/{code}` | the service that asked | answer gains `allows`, `services?` |
| `GET /leaves/answer/{code}` | person | answer gains `services?` |
| `GET /leaves`, `POST …/give` | person | `LeaveView` gains `services?`; `ended` gains `of?` (`"changes"`) |
| `POST /leaves/{leaveId}/token` | the service it was given to | `expiresAt` is one minute on for `change`; 409 `the leave was ended by a refusal of leaves that allow changes` |
| `POST /leaves/changes` | any service, by certificate | `{instance, counts: [{leave, answered, refused, first, last}]}` → 204. An entry whose leave does not name the caller, or is unknown, is dropped; the rest are applied. 400 over 1,000 entries; 429 over 600 reports a minute of one service on one instance of the control plane; past 100 instances of one named service for a leave the rest are kept together as `other` |
| `GET /leaves/{leaveId}/changes` | the service it was given to, or the person who gave it | → `{leave, services: [{project, name, answered, refused, first?, last?}]}`, every named service listed; 404 for anyone else and for a read-only leave |

## On existing endpoints

| Route | Caller | Does |
|---|---|---|
| `PUT /organizations/{organizationId}/acting/changes` | owner | `{admitted: Boolean}`; in the organization's history; 403 for a member |
| `GET /organizations/{organizationId}` | as today | gains whether leaves that allow changes are admitted |
| `GET /installation` | as today | gains `changingForPeople`, `changeLeaveBound` |

## What a principal whose leave allows changes is answered

403 `a leave that allows changes opens nothing of the control plane`, on every route, and nothing
is counted in `leave_reads`.

## Command line

```text
ankka leaves give <code> [--yes]     # "allows:  changes at <service> of <project>", one line per service
ankka leaves list [-o json]          # ALLOWS says "changes"; a column AT names the services
ankka leaves changes <leave> [-o json]
ankka organizations acting admit|refuse <organization> --changes
```

`docs/reference/cli.md` is regenerated.

## Console

| Page | Does |
|---|---|
| `/leaves/answer` | a leave that allows changes is shown under its own heading, with each service and project listed, in a treatment a read-only request never has (words and shape, not colour alone) |
| `/leaves` | a "Changes at" column; the change counts beside the read counts |
| organization | leaves that allow changes: admitted or refused, with the change for an owner; disabled, saying why, while acting for people is refused |

`PUT …/acting/changes` and `GET /leaves/{leaveId}/changes` are exercised through the console;
`POST /leaves/changes` joins `notThroughTheConsole`.

## Settings

As in [data-model.md](../data-model.md).
