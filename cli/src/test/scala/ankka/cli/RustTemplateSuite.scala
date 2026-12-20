package ankka.cli

import java.nio.file.Files

/**
 * `ankka init --language rust`, hosted as a process: see `PolyglotTemplateSuite`. Needs `cargo` on
 * PATH, and Docker for the project's slow test and its image.
 */
class RustTemplateSuite extends PolyglotTemplateSuite(Language.Rust, "cargo"):

  test("the project's own lints and tests pass against this commit's crate") {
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
    val (code, output) = run("cargo", "test", "--features", "slow")
    assertEquals(code, 0, "cargo test --features slow")
    val results = output.linesIterator.filter(_.startsWith("test result:")).toVector
    assert(results.nonEmpty, output)
    assert(results.forall(_.contains(" 0 ignored")), s"a test was ignored, not run: $results")
    assert(output.contains("test an_item_survives_a_restart_and_is_listed ... ok"), output)
  }

  for platform <- Seq("linux/amd64", "linux/arm64") do
    test(s"its image for $platform holds its one executable and no language runtime") {
      // The crate is this repository's, outside the image's build: it is copied in beside the
      // project, as a registry would give it.
      val crate = project.resolve("vendor/ankka")
      if !Files.exists(crate) then
        Files.createDirectories(crate.getParent)
        val source = repoRoot.resolve("sdks/rust/ankka").toString
        assertEquals(run("cp", "-RL", source, crate.toString)._1, 0, "the crate is copied")
        // Out of its workspace, whose lints are not a published crate's either.
        val manifest = crate.resolve("Cargo.toml")
        val stated   = Files.readString(manifest)
        Files.writeString(manifest, stated.replace("[lints]\nworkspace = true\n", "")): Unit
        val cargoToml = project.resolve("Cargo.toml")
        val pointed   = Files.readString(cargoToml)
        Files.writeString(cargoToml, pointed.replace(source, "vendor/ankka")): Unit
      val image = s"$Name:template-suite-${platform.stripPrefix("linux/")}"
      val built =
        run("docker", "buildx", "build", "--load", "--platform", platform, "-t", image, ".")
      assertEquals(built._1, 0, "docker buildx build")
      val (code, container) = run("docker", "create", "--platform", platform, image)
      assertEquals(code, 0, container)
      val id = container.trim.linesIterator.toVector.last
      try
        val listed = run("sh", "-c", s"docker export $id | tar -tf -")._2.linesIterator.toVector
        assert(listed.contains("service"), listed.toString)
        val shells = listed.filter(f => f.startsWith("bin/") || f.matches("(usr/)?lib/ld-.*"))
        assertEquals(shells.filterNot(_.endsWith("/")), Vector.empty, "a shell or a C library")
        val tools = listed.filter(f => f.contains("cargo") || f.contains("rustc"))
        assertEquals(tools, Vector.empty, "a language's toolchain")
        // Compiled on this machine for the other architecture, so it is asked which it is: the
        // machine field of its ELF header.
        val binary = Files.createTempDirectory("ankka-rust-image").resolve("service")
        assertEquals(run("docker", "cp", s"$id:/service", binary.toString)._1, 0, "docker cp")
        val header  = Files.readAllBytes(binary).take(20).map(_ & 0xff)
        val machine = header(18) | (header(19) << 8)
        assertEquals(machine, if platform == "linux/amd64" then 0x3e else 0xb7, "its architecture")
      finally run("docker", "rm", id): Unit
    }
