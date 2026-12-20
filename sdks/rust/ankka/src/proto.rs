//! The protocol's messages and services, generated from the crate's copy of `protocol/` by
//! `build.rs`, and beside them the crate's own messages (`proto/`): what a call into a
//! [`Service`](crate::Service) and a call out of a handler are handed as.

// Comments are the protocol files' own, written for protobuf rather than rustdoc.
#[allow(missing_docs, clippy::all, rustdoc::all)]
pub mod ankka {
    pub mod protocol {
        pub mod v1 {
            include!(concat!(env!("OUT_DIR"), "/ankka.protocol.v1.rs"));
        }
    }
    pub mod rust {
        pub mod v1 {
            include!(concat!(env!("OUT_DIR"), "/ankka.rust.v1.rs"));
        }
    }
}

pub use ankka::protocol::v1::*;
pub use ankka::rust::v1::*;

/// The protocol's services: the servers the platform's own program calls, and the client back to
/// it.
#[allow(missing_docs, clippy::all, rustdoc::all)]
#[doc(hidden)]
pub mod services {
    include!(concat!(env!("OUT_DIR"), "/services/ankka.protocol.v1.rs"));
}
