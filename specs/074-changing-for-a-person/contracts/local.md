# Contract: the desk, on a developer's machine and in tests

Additions to `specs/073-acting-for-a-person/contracts/local.md`.

- The desk accepts `allows: "change"` with `services` under the control plane's rules for shape
  (one to ten, no reach, not with `read`); it has no settings and no organizations, so it refuses
  nothing else, and its bound for such a leave is one hour.
- Tokens under such a leave live one minute and carry `services`.
- `GET /_ankka/desk/requests` and `/_ankka/desk/leaves` carry `allows` and `services`.
- `POST /leaves/changes` and `GET /leaves/{leaveId}/changes` are answered from memory, with the
  control plane's bodies. `LeaveContractSuite` holds both to the control plane.
- A service of a local project is named `{project: "<the project's name>", name}`; every service
  `ankka local up` starts knows both.

```text
ankka local leaves list                       # ALLOWS and AT, as `ankka leaves list`
ankka local leaves give <code> --as <subject> # prints the terms first, "changes at …" included
```

The local console's "Leaves" panel shows a request that allows changes with its services, in the
words the console uses.
