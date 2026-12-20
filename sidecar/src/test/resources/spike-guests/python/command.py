# One command's work, as CPython's WASI build does it: the same input and output as command.js.
import json
import sys

given = json.load(sys.stdin)
text = json.dumps(given["cart"], separators=(",", ":"))
out = text
for _ in range(given["times"]):
    cart = json.loads(text)
    cart["items"].append(given["line"])
    out = json.dumps(cart, separators=(",", ":"))
sys.stdout.write(out)
