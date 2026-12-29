//! People who answer the leaves a handler asks for, in a unit test.

use std::cell::RefCell;
use std::collections::{BTreeMap, HashMap, VecDeque};
use std::rc::Rc;

use prost::Message;

use crate::effects::{CommandError, ErrorCode};
use crate::host::native::leave_refusal;
use crate::host::{Import, NativeHost};
use crate::proto;
use crate::services::{ServiceRef, ServiceResponse};

const NOT_OPEN: &str = "no leave request is open to you under that code";
const NO_SUCH_LEAVE: &str = "no such leave";

/// How long a request is open, a token lives and a leave lasts when its terms do not say, in
/// milliseconds: the control plane's.
const OPEN_FOR: i64 = 10 * 60 * 1000;
const TOKEN_LIFE: i64 = 5 * 60 * 1000;
const BOUND: i64 = 8 * 60 * 60 * 1000;

/// How long a token under a leave that allows changes lives, and such a leave lasts.
const CHANGE_TOKEN_LIFE: i64 = 60 * 1000;
const CHANGE_BOUND: i64 = 60 * 60 * 1000;

/// Answers the calls about a person's leave for unit tests, as the control plane would. A handler
/// asks; the test gives the leave or declines it by its code; and the handler finds out, takes
/// tokens (`token-under-leave-1`) and ends it. A call of another service made under the leave goes
/// to [`ScriptedServices`](super::ScriptedServices), its `Authorization` the token. Clones share
/// what they hold.
///
/// ```ignore
/// let leaves = ScriptedLeaves::new();
/// with_leaves(&leaves, || kit.post("/meetings/42/leave", &()));
/// let leave = leaves.give("code-1", "ada");
/// ```
#[derive(Debug, Clone, Default)]
pub struct ScriptedLeaves {
    held: Rc<RefCell<Desk>>,
}

#[derive(Debug, Default)]
struct Desk {
    leaves: Vec<Held>,
    refusals: VecDeque<CommandError>,
    control_plane: HashMap<String, ServiceResponse>,
}

#[derive(Debug)]
struct Held {
    id: String,
    code: String,
    terms: proto::AskLeaveRequest,
    standing: Standing,
    reads: BTreeMap<String, (i64, i64)>,
    changes: HashMap<ServiceRef, (i64, i64)>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
enum Standing {
    Open,
    Given {
        person: String,
        bound: i64,
        /// Who ended it, once somebody has.
        ended: Option<&'static str>,
    },
    Declined,
    Lapsed,
}

impl Desk {
    fn add(&mut self, terms: proto::AskLeaveRequest) -> &mut Held {
        let n = self.leaves.len() + 1;
        self.leaves.push(Held {
            id: format!("leave-{n}"),
            code: format!("code-{n}"),
            terms,
            standing: Standing::Open,
            reads: BTreeMap::new(),
            changes: HashMap::new(),
        });
        self.leaves.last_mut().expect("just added")
    }

    /// The request under `code`, which a test answers.
    fn open(&mut self, code: &str) -> &mut Held {
        self.leaves
            .iter_mut()
            .find(|l| l.code == code && l.standing == Standing::Open)
            .unwrap_or_else(|| panic!("no leave request is open under '{code}'"))
    }

    /// The leave `id`, once given.
    fn given(&mut self, id: &str) -> Result<&mut Held, CommandError> {
        self.leaves
            .iter_mut()
            .find(|l| l.id == id && matches!(l.standing, Standing::Given { .. }))
            .ok_or_else(|| CommandError::new(ErrorCode::NotFound, NO_SUCH_LEAVE))
    }

    /// The leave `id`, given and not ended.
    fn standing(&mut self, id: &str) -> Result<&mut Held, CommandError> {
        let held = self.given(id)?;
        match held.standing {
            Standing::Given {
                ended: Some(by), ..
            } => Err(CommandError::new(
                ErrorCode::Conflict,
                format!("the leave was ended by the {by}"),
            )),
            _ => Ok(held),
        }
    }
}

/// Why the control plane refuses to ask for `terms`, if it does.
fn problem_of(terms: &proto::AskLeaveRequest) -> Option<&'static str> {
    let (change, named) = (terms.allows == "change", &terms.services);
    if terms.allows != "read" && !change {
        Some("a leave allows 'read' or 'change'")
    } else if !change && !named.is_empty() {
        Some("a read-only leave names no service")
    } else if change && named.is_empty() {
        Some("a leave that allows changes names the services it allows them at")
    } else if named.len() > 10 {
        Some("a leave names at most 10 services")
    } else if named.iter().any(|s| s.project == "platform") {
        Some("a leave cannot name the control plane")
    } else if change && !terms.organizations.is_empty() {
        Some("a leave that allows changes states no reach")
    } else if terms.reference.trim().is_empty() {
        Some("a leave needs a reference: the service's own word for what it is for")
    } else {
        None
    }
}

impl Held {
    fn allows_changes(&self) -> bool {
        self.terms.allows == "change"
    }

    fn give(&mut self, person: &str) -> String {
        let bound = if self.allows_changes() {
            CHANGE_BOUND
        } else {
            BOUND
        };
        let lasts = self.terms.lasts_seconds.map_or(bound, |s| s * 1000);
        self.standing = Standing::Given {
            person: person.to_string(),
            bound: crate::host::now() + lasts,
            ended: None,
        };
        self.id.clone()
    }

    fn end(&mut self, by: &'static str) {
        if let Standing::Given { ended, .. } = &mut self.standing {
            ended.get_or_insert(by);
        }
    }
}

impl ScriptedLeaves {
    /// Nobody has asked for anything.
    pub fn new() -> ScriptedLeaves {
        ScriptedLeaves::default()
    }

    /// Every leave asked for, in order, as the runtime received it. The first is under `code-1`, the
    /// second under `code-2`.
    pub fn asked(&self) -> Vec<proto::AskLeaveRequest> {
        let held = self.held.borrow();
        held.leaves.iter().map(|l| l.terms.clone()).collect()
    }

    /// Gives the leave asked for under `code`, as `person`; answers the leave's id.
    ///
    /// # Panics
    ///
    /// When no request is open under `code`, as [`decline`](Self::decline) and
    /// [`lapse`](Self::lapse) do.
    pub fn give(&self, code: &str, person: &str) -> String {
        self.held.borrow_mut().open(code).give(person)
    }

    /// Declines the leave asked for under `code`.
    pub fn decline(&self, code: &str) {
        self.held.borrow_mut().open(code).standing = Standing::Declined;
    }

    /// Lets the request under `code` lapse, as one nobody answers does.
    pub fn lapse(&self, code: &str) {
        self.held.borrow_mut().open(code).standing = Standing::Lapsed;
    }

    /// A leave `person` gave before the test began, for `reference`; answers its id.
    pub fn given(&self, person: &str, reference: &str) -> String {
        let terms = proto::AskLeaveRequest {
            allows: "read".to_string(),
            reference: reference.to_string(),
            ..Default::default()
        };
        self.held.borrow_mut().add(terms).give(person)
    }

    /// A leave `person` gave before the test began, for `reference`, that allows changes at
    /// `services`; answers its id.
    pub fn given_changing(
        &self,
        person: &str,
        services: impl IntoIterator<Item = impl Into<ServiceRef>>,
        reference: &str,
    ) -> String {
        let named = services.into_iter().map(|s| s.into().to_proto());
        let terms = proto::AskLeaveRequest {
            allows: "change".to_string(),
            reference: reference.to_string(),
            services: named.collect(),
            ..Default::default()
        };
        self.held.borrow_mut().add(terms).give(person)
    }

    /// What `service`, which `leave` names, has told of the changes asked of it under the leave: the
    /// kit makes none, so the test says. Until it does, each is none.
    ///
    /// # Panics
    ///
    /// When no such leave was given, or it does not name `service`.
    pub fn changes(
        &self,
        leave: &str,
        service: impl Into<ServiceRef>,
        answered: i64,
        refused: i64,
    ) -> &ScriptedLeaves {
        let service = service.into();
        let mut desk = self.held.borrow_mut();
        let Ok(held) = desk.given(leave) else {
            panic!("no leave '{leave}' was given")
        };
        assert!(
            held.terms.services.contains(&service.to_proto()),
            "the leave '{leave}' does not name {service}"
        );
        held.changes.insert(service, (answered, refused));
        drop(desk);
        self
    }

    /// Ends `leave`, as the person who gave it.
    ///
    /// # Panics
    ///
    /// When no such leave was given.
    pub fn end(&self, leave: &str) {
        match self.held.borrow_mut().given(leave) {
            Ok(held) => held.end("person"),
            Err(_) => panic!("no leave '{leave}' was given"),
        }
    }

    /// Whether `leave` was given and has not ended.
    pub fn stands(&self, leave: &str) -> bool {
        self.held.borrow_mut().standing(leave).is_ok()
    }

    /// The next call, whichever it is, is refused with `code` and `message`; `Unavailable` is a
    /// control plane that does not answer.
    pub fn refuse(&self, code: ErrorCode, message: impl Into<String>) -> &ScriptedLeaves {
        let refusal = CommandError::new(code, message.into());
        self.held.borrow_mut().refusals.push_back(refusal);
        self
    }

    /// What the control plane answers a read of `path`, its query included, under any leave. A read
    /// of a path with no answer fails the test, naming it.
    pub fn control_plane(&self, path: &str, answer: ServiceResponse) -> &ScriptedLeaves {
        let mut held = self.held.borrow_mut();
        held.control_plane.insert(path.to_string(), answer);
        drop(held);
        self
    }

    fn respond(&self, import: Import, request: &[u8]) -> Result<Vec<u8>, CommandError> {
        let mut desk = self.held.borrow_mut();
        if let Some(refusal) = desk.refusals.pop_front() {
            return Err(refusal);
        }
        let now = crate::host::now();
        Ok(match import {
            Import::AskLeave => {
                let terms: proto::AskLeaveRequest = read(request);
                if let Some(problem) = problem_of(&terms) {
                    return Err(CommandError::new(ErrorCode::BadRequest, problem));
                }
                let asked = proto::LeaveAsked {
                    code: desk.add(terms).code.clone(),
                    address: None,
                    open_until_millis: now + OPEN_FOR,
                };
                proto::AskLeaveReply {
                    reply: Some(proto::ask_leave_reply::Reply::Asked(asked)),
                }
                .encode_to_vec()
            }
            Import::LeaveOutcome => {
                use proto::LeaveState;
                let request: proto::LeaveOutcomeRequest = read(request);
                let held = desk.leaves.iter().find(|l| l.code == request.code);
                let held = held.ok_or_else(|| CommandError::new(ErrorCode::NotFound, NOT_OPEN))?;
                let state = |state: LeaveState| proto::LeaveStanding {
                    state: state as i32,
                    ..Default::default()
                };
                let standing = match &held.standing {
                    Standing::Open => state(LeaveState::LeaveOpen),
                    Standing::Declined => state(LeaveState::LeaveDeclined),
                    Standing::Lapsed => state(LeaveState::LeaveLapsed),
                    Standing::Given { person, bound, .. } => proto::LeaveStanding {
                        state: LeaveState::LeaveGiven as i32,
                        leave: Some(held.id.clone()),
                        person: Some(proto::LeavePerson {
                            subject: person.clone(),
                            display: None,
                        }),
                        bound_millis: Some(*bound),
                        allows: held.terms.allows.clone(),
                        services: held.terms.services.clone(),
                    },
                };
                proto::LeaveOutcomeReply {
                    reply: Some(proto::leave_outcome_reply::Reply::Standing(standing)),
                }
                .encode_to_vec()
            }
            Import::LeaveToken => {
                let request: proto::LeaveTokenRequest = read(request);
                let held = desk.standing(&request.leave)?;
                let life = if held.allows_changes() {
                    CHANGE_TOKEN_LIFE
                } else {
                    TOKEN_LIFE
                };
                let token = proto::TokenUnderLeave {
                    token: format!("token-under-{}", held.id),
                    expires_at_millis: now + life,
                };
                proto::LeaveTokenReply {
                    reply: Some(proto::leave_token_reply::Reply::Token(token)),
                }
                .encode_to_vec()
            }
            Import::EndLeave => {
                let request: proto::EndLeaveRequest = read(request);
                desk.given(&request.leave)?.end("service");
                proto::EndLeaveReply { error: None }.encode_to_vec()
            }
            Import::LeaveReads => {
                let request: proto::LeaveReadsRequest = read(request);
                let reads = &desk.given(&request.leave)?.reads;
                let readings =
                    reads
                        .iter()
                        .map(|(reading, (answered, refused))| proto::LeaveReading {
                            reading: reading.clone(),
                            answered: *answered,
                            refused: *refused,
                        });
                proto::LeaveReadsReply {
                    readings: readings.collect(),
                    error: None,
                }
                .encode_to_vec()
            }
            Import::LeaveChanges => {
                let request: proto::LeaveChangesRequest = read(request);
                let held = desk.given(&request.leave)?;
                if !held.allows_changes() {
                    return Err(CommandError::new(ErrorCode::NotFound, NO_SUCH_LEAVE));
                }
                let told = held.terms.services.iter().map(|named| {
                    let service = ServiceRef::from_proto(named.clone());
                    let (answered, refused) =
                        held.changes.get(&service).copied().unwrap_or_default();
                    proto::ServiceChanges {
                        project: service.project,
                        name: service.name,
                        answered,
                        refused,
                    }
                });
                proto::LeaveChangesReply {
                    services: told.collect(),
                    error: None,
                }
                .encode_to_vec()
            }
            Import::ControlPlaneRead => {
                let request: proto::ControlPlaneReadRequest = read(request);
                if desk.standing(&request.leave)?.allows_changes() {
                    return Err(CommandError::new(
                        ErrorCode::Forbidden,
                        "a leave that allows changes opens nothing of the control plane",
                    ));
                }
                let path = &request.path;
                let answer = desk.control_plane.get(path).cloned().unwrap_or_else(|| {
                    panic!(
                        "no answer for the control plane's {path}: say what it is with \
                         ScriptedLeaves::control_plane"
                    )
                });
                let reading = format!("GET {}", path.split('?').next().unwrap_or(path));
                let held = desk.standing(&request.leave)?;
                let (answered, refused) = held.reads.entry(reading).or_default();
                if answer.status < 400 {
                    *answered += 1;
                } else {
                    *refused += 1;
                }
                proto::ControlPlaneReadReply {
                    reply: Some(proto::control_plane_read_reply::Reply::Response(
                        answer.to_proto(),
                    )),
                }
                .encode_to_vec()
            }
            other => panic!("the leaves double answers only calls about a leave, not {other:?}"),
        })
    }
}

fn read<T: Message + Default>(request: &[u8]) -> T {
    T::decode(request).unwrap_or_else(|e| panic!("a call about a leave that does not decode: {e}"))
}

impl NativeHost for ScriptedLeaves {
    fn call(&self, import: Import, request: &[u8]) -> Vec<u8> {
        self.respond(import, request)
            .unwrap_or_else(|refusal| leave_refusal(import, refusal.to_proto()))
    }
}

/// Runs `f` with `leaves` answering every call about a person's leave its handlers make on this
/// thread. With none given, each is refused as unavailable, as where no control plane is reachable.
pub fn with_leaves<T>(leaves: &ScriptedLeaves, f: impl FnOnce() -> T) -> T {
    crate::host::with_native_leaves(leaves.clone(), f)
}
