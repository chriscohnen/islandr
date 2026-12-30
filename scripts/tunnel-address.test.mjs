// The interface commands on the settings page name the hub's address; it has to be the
// one the server hands out (Settings.hubIp4/hubIp6), or devices ask a hub that is not there.
import { test } from "node:test";
import assert from "node:assert/strict";
import { hubAddress } from "../src/main/resources/META-INF/resources/js/tunnelAddress.js";

test("BR-049: the hub takes the first address of either family", () => {
  assert.equal(hubAddress("10.8.0.0/24"), "10.8.0.1/24");
  assert.equal(hubAddress("fd11::/64"), "fd11::1/64");
  assert.equal(hubAddress("fd00:0:0:42::/64"), "fd00:0:0:42::1/64");
  assert.equal(hubAddress("172.16.5.128/25"), "172.16.5.129/25");
});

test("an address inside the subnet counts as the subnet it lies in", () => {
  assert.equal(hubAddress(" 10.8.0.7/24 "), "10.8.0.1/24");
  assert.equal(hubAddress("fd11::abcd/64"), "fd11::1/64");
  assert.equal(hubAddress("2001:db8:1:2:3:4:5:6/48"), "2001:db8:1::1/48");
});

test("what is not a subnet gives no address", () => {
  for (const text of ["", null, undefined, "10.8.0.0", "10.8.0.0/33", "10.8.0.300/24", "fd11::/129", "fd11::zz/64", "hub/24", "10.8.0.0/24/1"]) {
    assert.equal(hubAddress(text), null, String(text));
  }
});
