// One command's work, as a Javy module does it: a cart and a line on standard input, the cart with
// the line in it on standard output. With ANKKA_SPIKE_TIMES in the input, so many times over.
function read() {
  const chunks = [];
  let total = 0;
  for (;;) {
    const buffer = new Uint8Array(4096);
    const n = Javy.IO.readSync(0, buffer);
    if (n <= 0) break;
    chunks.push(buffer.subarray(0, n));
    total += n;
  }
  const all = new Uint8Array(total);
  let at = 0;
  for (const chunk of chunks) {
    all.set(chunk, at);
    at += chunk.length;
  }
  return new TextDecoder().decode(all);
}

const given = JSON.parse(read());
const text = JSON.stringify(given.cart);
let out = text;
for (let i = 0; i < given.times; i++) {
  const cart = JSON.parse(text);
  cart.items.push(given.line);
  out = JSON.stringify(cart);
}
Javy.IO.writeSync(1, new TextEncoder().encode(out));
