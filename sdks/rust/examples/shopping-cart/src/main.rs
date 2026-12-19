//! The shopping cart as a process: what its container runs, beside the platform's own program.

// docs:start process-main
fn main() {
    ankka::process::run(shopping_cart::build)
}
// docs:end process-main
