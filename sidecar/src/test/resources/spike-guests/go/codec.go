package main

import "strconv"

// reader reads the fields of the guest's own types, in any order, refusing what it does not know.
type reader struct {
	b []byte
	i int
}

func (r *reader) next() byte {
	for r.b[r.i] == ' ' || r.b[r.i] == '\n' || r.b[r.i] == '\t' || r.b[r.i] == '\r' {
		r.i++
	}
	return r.b[r.i]
}

func (r *reader) take(c byte) bool {
	if r.next() != c {
		return false
	}
	r.i++
	return true
}

func (r *reader) want(c byte) {
	if !r.take(c) {
		panic("expected " + string(rune(c)) + " at " + strconv.Itoa(r.i))
	}
}

func (r *reader) str() string {
	r.want('"')
	from := r.i
	for r.b[r.i] != '"' && r.b[r.i] != '\\' {
		r.i++
	}
	if r.b[r.i] == '"' {
		r.i++
		return string(r.b[from : r.i-1])
	}
	for r.b[r.i] != '"' {
		if r.b[r.i] == '\\' {
			r.i++
		}
		r.i++
	}
	r.i++
	s, err := strconv.Unquote(string(r.b[from-1 : r.i]))
	if err != nil {
		panic(err)
	}
	return s
}

func (r *reader) int() int32 {
	r.next()
	negative := r.take('-')
	var v int32
	for r.b[r.i] >= '0' && r.b[r.i] <= '9' {
		v = v*10 + int32(r.b[r.i]-'0')
		r.i++
	}
	if negative {
		return -v
	}
	return v
}

func (r *reader) bool() bool {
	if r.next() == 't' {
		r.i += 4
		return true
	}
	r.i += 5
	return false
}

func (r *reader) object(field func(string)) {
	r.want('{')
	if r.take('}') {
		return
	}
	for {
		name := r.str()
		r.want(':')
		field(name)
		if !r.take(',') {
			break
		}
	}
	r.want('}')
}

func (r *reader) line() (l line) {
	r.object(func(name string) {
		switch name {
		case "productId":
			l.ProductID = r.str()
		case "name":
			l.Name = r.str()
		case "quantity":
			l.Quantity = r.int()
		default:
			panic(name)
		}
	})
	return
}

func (r *reader) cart() (c cart) {
	r.object(func(name string) {
		switch name {
		case "cartId":
			c.CartID = r.str()
		case "checkedOut":
			c.CheckedOut = r.bool()
		case "items":
			r.want('[')
			if r.take(']') {
				return
			}
			c.Items = append(c.Items, r.line())
			for r.take(',') {
				c.Items = append(c.Items, r.line())
			}
			r.want(']')
		default:
			panic(name)
		}
	})
	return
}

func appendString(b []byte, s string) []byte {
	for i := 0; i < len(s); i++ {
		if s[i] < ' ' || s[i] == '"' || s[i] == '\\' {
			return strconv.AppendQuote(b, s)
		}
	}
	return append(append(append(b, '"'), s...), '"')
}

func appendLine(b []byte, l line) []byte {
	b = appendString(append(b, `{"productId":`...), l.ProductID)
	b = appendString(append(b, `,"name":`...), l.Name)
	b = strconv.AppendInt(append(b, `,"quantity":`...), int64(l.Quantity), 10)
	return append(b, '}')
}

func appendCart(b []byte, c cart) []byte {
	b = appendString(append(b, `{"cartId":`...), c.CartID)
	b = append(b, `,"items":[`...)
	for i, l := range c.Items {
		if i > 0 {
			b = append(b, ',')
		}
		b = appendLine(b, l)
	}
	b = append(b, `],"checkedOut":`...)
	return append(strconv.AppendBool(b, c.CheckedOut), '}')
}
