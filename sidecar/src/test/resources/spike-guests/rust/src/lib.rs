//! The yardstick: what `module-languages.md` measures the other guests against.

use serde::{Deserialize, Serialize};
use std::cell::RefCell;

#[derive(Serialize, Deserialize, Clone)]
#[serde(rename_all = "camelCase")]
struct Line {
    product_id: String,
    name: String,
    quantity: i32,
}

#[derive(Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
struct Cart {
    cart_id: String,
    items: Vec<Line>,
    checked_out: bool,
}

#[derive(Serialize)]
struct Added<'a> {
    r#type: &'a str,
    item: &'a Line,
}

thread_local!(static HELD: RefCell<Cart> = RefCell::default());

#[unsafe(no_mangle)]
pub extern "C" fn guest_alloc(len: u32) -> u32 {
    let buffer = vec![0u8; len as usize].into_boxed_slice();
    Box::leak(buffer).as_mut_ptr() as u32
}

fn taken(ptr: u32, len: u32) -> &'static [u8] {
    unsafe { std::slice::from_raw_parts(ptr as *const u8, len as usize) }
}

fn given(bytes: Vec<u8>) -> u64 {
    thread_local!(static LAST: RefCell<Vec<u8>> = RefCell::default());
    let at = ((bytes.as_ptr() as u64) << 32) | bytes.len() as u64;
    LAST.set(bytes);
    at
}

#[unsafe(no_mangle)]
pub extern "C" fn guest_roundtrip(ptr: u32, len: u32, times: u32) -> u64 {
    let mut out = Vec::new();
    for _ in 0..times {
        let cart: Cart = serde_json::from_slice(taken(ptr, len)).unwrap();
        out = serde_json::to_vec(&cart).unwrap();
    }
    given(out)
}

#[unsafe(no_mangle)]
pub extern "C" fn guest_add(ptr: u32, len: u32) -> u64 {
    let line: Line = serde_json::from_slice(taken(ptr, len)).unwrap();
    let event = serde_json::to_vec(&Added {
        r#type: "ItemAdded",
        item: &line,
    })
    .unwrap();
    HELD.with_borrow_mut(|cart| {
        match cart
            .items
            .iter_mut()
            .find(|held| held.product_id == line.product_id)
        {
            Some(held) => held.quantity = held.quantity.wrapping_add(line.quantity),
            None => cart.items.push(line),
        }
    });
    given(event)
}
