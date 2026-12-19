package ankka.cli

import java.nio.file.Files

/**
 * `ankka init --language rust --hosting wasm`: see `PolyglotTemplateSuite`. Needs `cargo` on PATH,
 * with the `wasm32-unknown-unknown` target, and Docker for the project's slow tests.
 */
class RustWasmTemplateSuite extends PolyglotTemplateSuite(Language.Rust, "cargo"):

  override protected def hosting: Option[String] = Some("wasm")

  test("the project's own lints, module build and tests pass against this commit's crate") {
    val crate     = repoRoot.resolve("sdks/rust/ankka")
    val cargoToml = project.resolve("Cargo.toml")
    val pinned    = Files.readString(cargoToml)
    assert(pinned.contains(s"version = \"$Version\""), pinned)
    // Both the dependency and the dev-dependency pin the version; both point at this commit's crate.
    Files.writeString(
      cargoToml,
      pinned.replace(s"version = \"$Version\"", s"path = \"$crate\"")
    ): Unit

    assertEquals(run("cargo", "fmt", "--check")._1, 0, "cargo fmt")
    assertEquals(
      run("cargo", "clippy", "--all-targets", "--features", "slow", "--", "-D", "warnings")._1,
      0,
      "clippy"
    )
    assertEquals(run("cargo", "module")._1, 0, "cargo module (the release build for wasm32)")
    val module = project.resolve("target/wasm32-unknown-unknown/release/probe_service.wasm")
    assert(Files.isRegularFile(module), s"no module at $module")
    val (code, output) = run("cargo", "test", "--features", "slow")
    assertEquals(code, 0, "cargo test --features slow")
    val results = output.linesIterator.filter(_.startsWith("test result:")).toVector
    assert(results.nonEmpty, output)
    assert(results.forall(_.contains(" 0 ignored")), s"a test was ignored, not run: $results")
  }

  test("its image, run with nowhere to put the module, says what it holds") {
    val module = project.resolve("target/wasm32-unknown-unknown/release/probe_service.wasm")
    assume(Files.isRegularFile(module), "the module was not built")
    val image = s"$Name-module:template-suite"
    assertEquals(run("docker", "build", "-t", image, ".")._1, 0, "docker build")
    val (code, said) = run("docker", "run", "--rm", image)
    assertEquals(code, 1, said)
    assert(said.contains("this image holds an ankka module and was given nowhere to put it"), said)
  }
