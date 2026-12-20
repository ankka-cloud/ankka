# ankka

Build [ankka](https://github.com/ankka-cloud/ankka) services in Rust.

A Rust service is a process that the ankka runtime runs beside. Your functions decide what each command
does. The runtime owns everything stateful and distributed: the journal, sharding, snapshots, projections,
timers, HTTP, cluster formation and the agent loop. Event sourced and key value entities, workflows, views,
consumers, timed actions, agents, autonomous agents and HTTP endpoints are all declared and handled in your
code.

A service holds no database credential and no model key. It may use any library and open any connection.
[How a service is hosted](https://docs.ankka.cloud/concepts/hosting/) says what runs where.

## Installing

Every ankka release publishes this crate at the same version, so pin the version of the platform you
deploy to:

```toml
[dependencies]
ankka = "X.Y.Z"
serde = { version = "1", features = ["derive"] }

[dev-dependencies]
ankka = { version = "X.Y.Z", features = ["testkit"] }   # the integration testkit, which needs Docker
```

`ankka init --language rust` makes a project with all of this set up.

## An entity

```rust
use ankka::prelude::*;
use serde::{Deserialize, Serialize};

#[derive(Clone, Serialize, Deserialize)]
pub struct Count {
    pub value: i64,
}

#[derive(Clone, Serialize, Deserialize)]
#[serde(tag = "type")]
pub enum CounterEvent {
    Increased { by: i64 },
}

pub struct Counter;

impl Counter {
    fn increase(_: &Count, by: i64, _: &Context) -> Effect<CounterEvent, Done> {
        if by <= 0 {
            return effects::error(ErrorCode::BadRequest, "increase by at least one").into();
        }
        effects::persist(CounterEvent::Increased { by }).then_reply_value(Done)
    }

    fn get(count: &Count, _: (), _: &Context) -> ReadOnlyEffect<i64> {
        effects::reply(count.value)
    }
}

impl EventSourcedEntity for Counter {
    type State = Count;
    type Event = CounterEvent;
    const COMPONENT_ID: &'static str = "counter";

    fn empty_state(_: &str) -> Count {
        Count { value: 0 }
    }

    fn apply(count: Count, event: &CounterEvent) -> Count {
        match event {
            CounterEvent::Increased { by } => Count { value: count.value + by },
        }
    }

    fn handlers() -> Handlers<Counter> {
        Handlers::new()
            .command("increase", Counter::increase)
            .query("get", Counter::get)
    }
}

pub fn build() -> Service {
    Service::new("counter").register(Counter)
}

fn main() {
    ankka::process::run(build)
}
```

A handler returns an effect, which describes what should happen; the runtime carries it out. A query
returns a `ReadOnlyEffect`, so a query that tries to persist does not compile. `"increase"` and `"get"`
are the wire names. They are declared separately from the Rust function names so that renaming a
function never changes the protocol.

## Building and testing

```bash
cargo test                                               # in memory, with no runtime
cargo run                                                # the service, beside the sidecar
```

The unit testkits drive one component in memory and still round-trip every value through the codec:

```rust
use ankka::testkit::EventSourcedTestKit;

#[test]
fn increases() {
    let mut counter = EventSourcedTestKit::<Counter>::new("c-1");
    counter.command("increase", 3i64).reply::<ankka::Done>().unwrap();
    assert_eq!(counter.state().value, 3);
    assert!(counter.command("increase", 0i64).error().is_some());
}
```

A handler that may call something is an `async fn`: a workflow's step, a consumer, a route, an agent's
handler or tool. The unit testkits run those too.

With the `testkit` feature, `AnkkaTestKit` runs the service with the real runtime image against a
throwaway Postgres, in Docker: the service is served by the test, where a debugger reaches it.

## Documentation

- [Your first service in Rust](https://docs.ankka.cloud/get-started/first-service-rust/)
- [Rust SDK reference](https://docs.ankka.cloud/reference/rust-sdk/): every component kind's trait,
  effects and testkit
- [Testing](https://docs.ankka.cloud/build/testing/)
- [Services in other languages](https://docs.ankka.cloud/concepts/polyglot/): how the runtime and your code divide the work

## License

Apache-2.0
