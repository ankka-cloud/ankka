//! What must not compile, so that it is a type error and not a convention someone forgot: a query
//! is given only a `ReadOnlyEffect`, so one that tries to persist does not compile; and a graph
//! consumer answers only with elements, so one that tries to produce a message of its own, under a
//! key of its own, does not either; nor does a command that tries to call another component;
//! nor does an endpoint that does not say who may call it.

#[test]
fn what_must_not_compile_does_not() {
    trybuild::TestCases::new().compile_fail("tests/compile_fail/*.rs");
}

/// What answers more than once builds: a route that streams, a socket, a streamed reply, a
/// watched view and a tool that waits for a person.
#[test]
fn what_answers_more_than_once_builds() {
    trybuild::TestCases::new().pass("tests/process_only/*.rs");
}
