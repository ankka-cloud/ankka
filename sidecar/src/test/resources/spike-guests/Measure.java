import com.dylibso.chicory.compiler.InterpreterFallback;
import com.dylibso.chicory.compiler.MachineFactoryCompiler;
import com.dylibso.chicory.runtime.ImportValues;
import com.dylibso.chicory.runtime.Instance;
import com.dylibso.chicory.wasi.WasiExitException;
import com.dylibso.chicory.wasi.WasiOptions;
import com.dylibso.chicory.wasi.WasiPreview1;
import com.dylibso.chicory.wasm.Parser;
import com.dylibso.chicory.wasm.WasmModule;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Function;

/**
 * What a module in another language costs under the platform's module host: the measurements of
 * specs/072-hosting-choice/module-languages.md. Run by measure.sh, once with Chicory and once, its
 * imports renamed, with Endive.
 *
 * A module is compiled as `ModuleLoader` compiles one. Unlike it, WASI preview 1 is offered, with
 * empty options: this is the loader the question is about, not the platform's.
 */
public class Measure {

  static final String LINE = "{\"productId\":\"p-3\",\"name\":\"Fountain pen\",\"quantity\":1}";

  static String cart() {
    var items = new StringBuilder();
    for (int i = 0; items.length() < 1080; i++) {
      if (i > 0) items.append(',');
      items.append("{\"productId\":\"p-" + i + "\",\"name\":\"Fountain pen, blue " + i + "\",\"quantity\":" + i + "}");
    }
    return "{\"cartId\":\"cart-1\",\"items\":[" + items + "],\"checkedOut\":false}";
  }

  public static void main(String[] args) throws Exception {
    var path = Path.of(args[1]);
    if (args[0].equals("exports")) exports(args[2], path);
    else command(args[2], path, args.length > 3 ? Path.of(args[3]) : null);
  }

  record Compiled(WasmModule module, Function<Instance, com.dylibso.chicory.runtime.Machine> factory, String how) {}

  /** Compiled with the interpreter refused, so a function too large for a JVM method is named. */
  static Compiled compile(Path path) {
    var module = Parser.parse(path);
    try {
      var whole = MachineFactoryCompiler.builder(module).withInterpreterFallback(InterpreterFallback.FAIL).compile();
      return new Compiled(module, whole, "whole");
    } catch (RuntimeException e) {
      System.err.println("left to the interpreter: " + e.getMessage());
      return new Compiled(module, MachineFactoryCompiler.compile(module), "with functions left to the interpreter");
    }
  }

  static Instance build(Compiled compiled, WasiOptions options, boolean start) {
    var wasi = WasiPreview1.builder().withOptions(options).build();
    return Instance.builder(compiled.module())
        .withImportValues(ImportValues.builder().addFunction(wasi.toHostFunctions()).build())
        .withMachineFactory(compiled.factory())
        .withStart(start)
        .build();
  }

  static void exports(String name, Path path) throws Exception {
    long from = System.nanoTime();
    var compiled = compile(path);
    var instance = build(compiled, WasiOptions.builder().build(), false);
    boolean starts = has(compiled.module(), "_initialize");
    if (starts) instance.export("_initialize").apply();
    long ready = (System.nanoTime() - from) / 1_000_000;

    long again = System.nanoTime();
    for (int i = 0; i < 10; i++) {
      var fresh = build(compiled, WasiOptions.builder().build(), false);
      if (starts) fresh.export("_initialize").apply();
    }
    double fresh = (System.nanoTime() - again) / 10 / 1e6;

    row(name, path, compiled, ready, fresh, "encoding library", instance, "guest_roundtrip", "guest_add");
    if (has(compiled.module(), "guest_roundtrip_coded"))
      row(name, path, compiled, ready, fresh, "codec written out", instance, "guest_roundtrip_coded", "guest_add_coded");
  }

  static void row(
      String name, Path path, Compiled compiled, long ready, double fresh, String codec,
      Instance instance, String roundtrip, String add) throws Exception {
    var cart = cart().getBytes(StandardCharsets.UTF_8);
    var answered = call(instance, roundtrip, cart, 1);
    if (!answered.equals(cart())) throw new IllegalStateException(name + " answered " + answered);
    call(instance, roundtrip, cart, 2000);
    long from = System.nanoTime();
    call(instance, roundtrip, cart, 3000);
    double perKb = (System.nanoTime() - from) / 3000.0 / 1000 / (cart.length / 1024.0);

    var line = LINE.getBytes(StandardCharsets.UTF_8);
    var event = call(instance, add, line, -1);
    if (!event.equals("{\"type\":\"ItemAdded\",\"item\":" + LINE + "}")) throw new IllegalStateException(name + " answered " + event);
    for (int i = 0; i < 5000; i++) call(instance, add, line, -1);
    from = System.nanoTime();
    for (int i = 0; i < 5000; i++) call(instance, add, line, -1);
    double command = (System.nanoTime() - from) / 5000.0 / 1000;
    System.out.printf(
        "| %s | %s | %,d KB | %s | %.1f | %.1f | %d ms | %.2f ms | %d MiB |%n",
        name, codec, Files.size(path) / 1024, compiled.how(), perKb, command, ready, fresh,
        instance.memory().pages() / 16);
  }

  static String call(Instance instance, String export, byte[] input, int times) {
    int at = (int) instance.export("guest_alloc").apply(input.length)[0];
    instance.memory().write(at, input);
    long out = times < 0
        ? instance.export(export).apply(at, input.length)[0]
        : instance.export(export).apply(at, input.length, times)[0];
    return new String(instance.memory().readBytes((int) (out >>> 32), (int) out), StandardCharsets.UTF_8);
  }

  static boolean has(WasmModule module, String export) {
    for (int i = 0; i < module.exportSection().exportCount(); i++)
      if (module.exportSection().getExport(i).name().equals(export)) return true;
    return false;
  }

  /** A program that reads its work and writes its answer: the start, and then one command's work. */
  static void command(String name, Path path, Path home) throws Exception {
    long from = System.nanoTime();
    var compiled = compile(path);
    long ready = (System.nanoTime() - from) / 1_000_000;
    run(compiled, 0, home);
    from = System.nanoTime();
    for (int i = 0; i < 5; i++) run(compiled, 1, home);
    double start = (System.nanoTime() - from) / 5 / 1e6;
    run(compiled, 2000, home);
    from = System.nanoTime();
    run(compiled, 3000, home);
    double work = ((System.nanoTime() - from) / 1e6 - start) * 1000 / 3000;
    System.out.printf(
        "| %s | %,d KB | %s | %d ms | %.1f ms | %.0f |%n",
        name, Files.size(path) / 1024, compiled.how(), ready, start, work);
  }

  static void run(Compiled compiled, int times, Path home) {
    var input = "{\"times\":" + times + ",\"line\":" + LINE + ",\"cart\":" + cart() + "}";
    var out = new ByteArrayOutputStream();
    var err = new ByteArrayOutputStream();
    var options = WasiOptions.builder()
        .withStdin(new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)))
        .withStdout(out)
        .withStderr(err);
    if (home != null)
      options = options
          .withArguments(java.util.List.of("python", "/guest/command.py"))
          .withEnvironment("PYTHONHOME", "/")
          .withEnvironment("PYTHONDONTWRITEBYTECODE", "1")
          .withDirectory("/", home);
    try {
      build(compiled, options.build(), true);
    } catch (WasiExitException e) {
      if (e.exitCode() != 0) throw new IllegalStateException("exit " + e.exitCode() + ": " + err);
    }
    var expected = times == 0 ? cart() : cart().replace("],\"checkedOut\"", "," + LINE + "],\"checkedOut\"");
    if (!out.toString(StandardCharsets.UTF_8).equals(expected)) throw new IllegalStateException("answered " + out + err);
  }
}
