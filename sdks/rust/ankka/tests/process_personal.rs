//! Personal fields as a process keeps them: sealed and opened by the process itself, with the keys
//! the platform's own program gives it, held until a notice says their subject is erased.
#![cfg(feature = "process")]

mod served;

use std::sync::{Arc, Mutex};

use ankka::prelude::*;
use ankka::proto::{self, Payload, services};
use serde_json::{Value, json};
use served::stand_in::{Keys, StandIn, listener, run};
use served::{Answer, Entity, channel, payload, platform, serve};
use tonic::transport::Channel;

#[derive(Serialize, Deserialize)]
#[serde(tag = "type")]
enum PlayerEvent {
    Registered { email: Personal<String> },
}

#[derive(Serialize, Deserialize, Default)]
struct PlayerState {
    email: Option<Personal<String>>,
}

struct Player;

impl EventSourcedEntity for Player {
    type State = PlayerState;
    type Event = PlayerEvent;
    const COMPONENT_ID: &'static str = "player";
    const EVENT_MANIFEST: Option<&'static str> = Some("player-registered");

    fn empty_state(_: &str) -> PlayerState {
        PlayerState::default()
    }

    fn apply(_: PlayerState, event: &PlayerEvent) -> PlayerState {
        let PlayerEvent::Registered { email } = event;
        PlayerState {
            email: Some(email.clone()),
        }
    }

    fn handlers() -> Handlers<Player> {
        Handlers::new()
            .command(
                "register",
                |_: &PlayerState, email: String, ctx: &Context| {
                    let id = ctx.entity_id();
                    let subject = DataSubject::new(format!("player/{id}")).unwrap();
                    effects::persist(PlayerEvent::Registered {
                        email: Personal::present(subject, email),
                    })
                    .then_reply_value(Done)
                },
            )
            .query("email", |s: &PlayerState, (): (), _: &Context| {
                let email = s.email.clone().map(|e| e.or_else("erased".into()));
                effects::reply(email.unwrap_or_default())
            })
    }
}

fn build() -> Service {
    Service::new("ankka-rust").register(Player)
}

fn event(envelope: &Value) -> Payload {
    let mut event = payload(&json!({"type": "Registered", "email": envelope}));
    event.manifest = "player-registered".into();
    event
}

/// What the entity reads of one event written before it was asked.
async fn reads(channel: &Channel, envelope: &Value) -> Answer {
    let mut entity = Entity::open(channel.clone(), "player", "8c1f", None).await;
    entity.event(1, event(envelope));
    entity.command("email", payload(&())).await
}

/// Runs `test` on a process beside a platform whose keyring is `keys`.
fn beside(keys: Keys, test: impl AsyncFnOnce(Channel, Arc<Mutex<Keys>>)) {
    let keys = Arc::new(Mutex::new(keys));
    let (listener, address) = listener();
    let serving = serve(build, &address.to_string());
    platform().block_on(async {
        let program = StandIn {
            keys: Some(keys.clone()),
            ..Default::default()
        };
        run(program, listener);
        test(channel(serving.address()).await, keys).await;
    });
}

async fn until(what: &str, held: impl Fn() -> bool) {
    let deadline = std::time::Instant::now() + std::time::Duration::from_secs(10);
    while !held() {
        assert!(std::time::Instant::now() < deadline, "{what}");
        tokio::time::sleep(std::time::Duration::from_millis(5)).await;
    }
}

#[test]
fn a_field_is_sealed_in_the_journal_and_read_back_with_a_key_asked_for_once() {
    beside(Keys::default(), async |channel, keys| {
        let mut entity = Entity::open(channel.clone(), "player", "8c1f", None).await;
        let answer = entity
            .command("register", payload(&"ada@example.com".to_string()))
            .await;
        let Answer::Replied { events, .. } = answer else {
            panic!("{answer:?}")
        };
        let written: Value = serde_json::from_str(&events[0]).unwrap();
        let envelope = &written["email"];
        assert_eq!(envelope["project"], "brand");
        assert_eq!(envelope["subject"], "player/8c1f");
        assert!(!events[0].contains("ada"), "{}", events[0]);
        // Read by another conversation, as after a restart, with the key already held.
        for _ in 0..3 {
            assert_eq!(reads(&channel, envelope).await.reply(), "ada@example.com");
        }
        assert_eq!(keys.lock().unwrap().asked.len(), 1);
    });
}

#[test]
fn the_keys_fetched_ahead_of_a_payload_are_bounded() {
    beside(Keys::default(), async |channel, keys| {
        let envelope = |n| json!({"$personal": 1, "project": "brand", "subject": n, "c": ""});
        let extra: Vec<Value> = (0..5000).map(|n| envelope(format!("player/{n}"))).collect();
        let mut entity = Entity::open(channel.clone(), "player", "8c1f", None).await;
        entity.command("email", payload(&extra)).await;
        assert_eq!(keys.lock().unwrap().asked.len(), 128);
        // One no keyring could hold is not asked for at all.
        let nobody = [envelope("not a subject".to_string())];
        entity.command("email", payload(&nobody)).await;
        assert_eq!(keys.lock().unwrap().asked.len(), 128);
    });
}

#[test]
fn an_erasure_drops_the_key_before_it_is_acknowledged_and_the_field_reads_erased() {
    beside(Keys::default(), async |channel, keys| {
        let mut entity = Entity::open(channel.clone(), "player", "8c1f", None).await;
        let answer = entity
            .command("register", payload(&"ada@example.com".to_string()))
            .await;
        let Answer::Replied { events, .. } = answer else {
            panic!("{answer:?}")
        };
        let written: Value = serde_json::from_str(&events[0]).unwrap();
        {
            let mut keys = keys.lock().unwrap();
            let named = ("brand".to_string(), "player/8c1f".to_string());
            keys.keys.remove(&named);
            keys.erased.insert(named);
            let notice = proto::SubjectNotice {
                seq: 7,
                project: "brand".into(),
                subject: "player/8c1f".into(),
                rerun: false,
            };
            keys.notices
                .as_ref()
                .expect("the process listens")
                .send(Ok(notice))
                .unwrap();
        }
        until("the notice is acknowledged", || {
            keys.lock().unwrap().acked == [7]
        })
        .await;
        assert_eq!(reads(&channel, &written["email"]).await.reply(), "erased");
        // Nothing new is written of them.
        let mut entity = Entity::open(channel, "player", "8c1f", None).await;
        let Answer::Refused(refused) = entity
            .command("register", payload(&"again".to_string()))
            .await
        else {
            panic!("refused")
        };
        assert!(refused.message.contains("player/8c1f"), "{refused:?}");
        assert_eq!(refused.code, proto::ErrorCode::Conflict as i32);
    });
}

#[test]
fn a_discovery_forgets_every_key() {
    beside(Keys::default(), async |channel, keys| {
        let mut entity = Entity::open(channel.clone(), "player", "8c1f", None).await;
        let answer = entity
            .command("register", payload(&"ada@example.com".to_string()))
            .await;
        let Answer::Replied { events, .. } = answer else {
            panic!("{answer:?}")
        };
        let written: Value = serde_json::from_str(&events[0]).unwrap();
        let info = proto::SidecarInfo {
            protocol_version: "1.24".into(),
            runtime_version: "test".into(),
        };
        let mut client = services::discovery_client::DiscoveryClient::new(channel.clone());
        client.discover(info).await.unwrap();
        assert_eq!(
            reads(&channel, &written["email"]).await.reply(),
            "ada@example.com"
        );
        assert_eq!(keys.lock().unwrap().asked.len(), 2);
    });
}

#[test]
fn a_field_whose_key_cannot_be_had_is_unavailable_and_never_erased() {
    beside(
        Keys {
            away: true,
            ..Default::default()
        },
        async |channel, keys| {
            let envelope = json!({"$personal": 1, "project": "brand", "subject": "player/8c1f",
                "c": "AAECAwQFBgcICQoLZWOyeoWAunrgMfvun4oXAKFzXcKX0JP4kgdUt7lXHacD"});
            // The conversation ends: the platform opens another with the entity's next command.
            let mut entity = Entity::open(channel.clone(), "player", "8c1f", None).await;
            entity.event(1, event(&envelope));
            let ended = entity.ended("email", payload(&())).await;
            assert!(
                ended.message().contains("the keyring cannot be reached"),
                "{ended}"
            );
            // The keyring is back, and the same record reads.
            let mut key = [0u8; 32];
            key.iter_mut().enumerate().for_each(|(i, b)| *b = i as u8);
            {
                let mut keys = keys.lock().unwrap();
                keys.away = false;
                keys.keys
                    .insert(("brand".into(), "player/8c1f".into()), key);
            }
            assert_eq!(reads(&channel, &envelope).await.reply(), "ada@example.com");
        },
    );
}
