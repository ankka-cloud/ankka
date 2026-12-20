//! The service's configuration: the variables its descriptor sets, which a process reads from its
//! environment. The platform's own settings are not in it, but what it gives the process to use is,
//! the credentials of the service's bucket among it, so never read a variable whose name a caller
//! chose.

use prost::Message;

use crate::host::Import;
use crate::proto;

/// The value of the descriptor variable `name`: `None` when it is unset.
pub fn config(name: &str) -> Option<String> {
    if !crate::host::stands_in(Import::Config) {
        return std::env::var(name).ok();
    }
    let reply = crate::host::config(&proto::ConfigRequest {
        name: name.to_string(),
    });
    proto::ConfigReply::decode(reply.as_slice())
        .unwrap_or_else(|e| {
            panic!("the stand-in's answer to config({name:?}) is not a ConfigReply: {e}")
        })
        .value
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::host::{NativeHost, with_native_host};

    struct Env;

    impl NativeHost for Env {
        fn call(&self, import: Import, request: &[u8]) -> Vec<u8> {
            assert_eq!(import, Import::Config);
            let name = proto::ConfigRequest::decode(request).unwrap().name;
            let value = (name == "GREETING").then(|| "hello".to_string());
            proto::ConfigReply { value }.encode_to_vec()
        }
    }

    #[test]
    fn a_variable_is_read_from_whatever_answers_for_the_runtime() {
        with_native_host(Env, || {
            assert_eq!(config("GREETING").as_deref(), Some("hello"));
            assert_eq!(config("MISSING"), None);
        });
        assert_eq!(config("GREETING"), None, "no runtime: nothing is set");
    }
}
