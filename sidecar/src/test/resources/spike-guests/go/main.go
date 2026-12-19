// One guest for the standard toolchain (wasip1) and TinyGo (wasm-unknown and wasip1): the cart of
// module-languages.md, through encoding/json and through a codec written out by hand, which is what
// a generator would write.
package main

import (
	"encoding/json"
	"unsafe"
)

type line struct {
	ProductID string `json:"productId"`
	Name      string `json:"name"`
	Quantity  int32  `json:"quantity"`
}

type cart struct {
	CartID     string `json:"cartId"`
	Items      []line `json:"items"`
	CheckedOut bool   `json:"checkedOut"`
}

type added struct {
	Type string `json:"type"`
	Item line   `json:"item"`
}

var (
	held  cart
	input []byte // kept, so a collector does not take what the host wrote
	last  []byte
)

func main() {}

//go:wasmexport guest_alloc
func alloc(n uint32) uint32 {
	input = make([]byte, n)
	return uint32(uintptr(unsafe.Pointer(&input[0])))
}

func given(b []byte) uint64 {
	last = b
	return uint64(uintptr(unsafe.Pointer(&b[0])))<<32 | uint64(len(b))
}

func keep(l line) {
	for i := range held.Items {
		if held.Items[i].ProductID == l.ProductID {
			held.Items[i].Quantity += l.Quantity
			return
		}
	}
	held.Items = append(held.Items, l)
}

//go:wasmexport guest_roundtrip
func roundtrip(_, n, times uint32) uint64 {
	var out []byte
	for range times {
		var c cart
		if err := json.Unmarshal(input[:n], &c); err != nil {
			panic(err)
		}
		out, _ = json.Marshal(c)
	}
	return given(out)
}

//go:wasmexport guest_add
func add(_, n uint32) uint64 {
	var l line
	if err := json.Unmarshal(input[:n], &l); err != nil {
		panic(err)
	}
	out, _ := json.Marshal(added{"ItemAdded", l})
	keep(l)
	return given(out)
}

//go:wasmexport guest_roundtrip_coded
func roundtripCoded(_, n, times uint32) uint64 {
	var out []byte
	for range times {
		r := reader{b: input[:n]}
		c := r.cart()
		out = appendCart(make([]byte, 0, 2*n), c)
	}
	return given(out)
}

//go:wasmexport guest_add_coded
func addCoded(_, n uint32) uint64 {
	r := reader{b: input[:n]}
	l := r.line()
	out := append(make([]byte, 0, 2*n+32), `{"type":"ItemAdded","item":`...)
	out = append(appendLine(out, l), '}')
	keep(l)
	return given(out)
}
