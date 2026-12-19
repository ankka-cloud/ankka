//! What must not compile, so that it is a type error and not a convention someone forgot: a query
//! is given only a `ReadOnlyEffect`, so one that tries to persist does not compile; and a graph
//! consumer answers only with elements, so one that tries to produce a message of its own, under a
//! key of its own, does not either; nor does a command that tries to call another component;
//! nor does an endpoint that does not say who may call it.

#[test]
fn what_must_not_compile_does_not() {
    trybuild::TestCases::new().compile_fail("tests/compile_fail/*.rs");
}

/// What only a process can do does not build as a module, and does as a process: the same files,
/// with the features each hosting is built with.
#[test]
fn what_only_a_process_can_do_builds_as_a_process_alone() {
    let t = trybuild::TestCases::new();
    if cfg!(feature = "process") {
        t.pass("tests/process_only/*.rs");
    } else {
        t.compile_fail("tests/process_only/*.rs");
    }
}
