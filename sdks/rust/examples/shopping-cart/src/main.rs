//! The shopping cart as a process: what its container runs, beside the platform's own program. Built
//! with the `conformance` feature, it is the conformance reference, as the module is.

// docs:start process-main
#[cfg(not(feature = "conformance"))]
fn main() {
    ankka::process::run(shopping_cart::build)
}
// docs:end process-main

#[cfg(feature = "conformance")]
fn main() {
    ankka::process::run(shopping_cart::conformance::build)
}
