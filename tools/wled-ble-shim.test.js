const test = require("node:test");
const assert = require("node:assert/strict");
const shim = require("./wled-ble-shim.js");

test("http device urls are handled only when the shim is active", () => {
  const page = "http://192.168.1.9/";
  global.__wledBleActive = true;
  assert.equal(shim.isDeviceUrl("/json/si", page), true);
  assert.equal(shim.isDeviceUrl("http://192.168.1.9/presets.json", page), true);
  assert.equal(shim.isDeviceUrl("https://github.com/wled/WLED", page), false);
  global.__wledBleActive = false;
  assert.equal(shim.isDeviceUrl("/json/si", page), false);
});

test("wled-ble origin captures only that scheme", () => {
  global.__wledBleActive = false;
  const page = "wled-ble://a1b2c3d4e5f6/";
  assert.equal(shim.isDeviceUrl("/json/effects", page), true);
  assert.equal(shim.isDeviceUrl("https://wled.discourse.group/", page), false);
});

test("websocket heartbeat and live preview stay off the link", () => {
  assert.deepEqual(shim.classifyWsSend("p"), { kind: "pong" });
  assert.equal(shim.classifyWsSend('{"lv":true}').kind, "ignore");
  assert.equal(shim.classifyWsSend('{"lv":false}').kind, "ignore");
  assert.equal(shim.classifyWsSend('{"on":true,"v":true}').kind, "forward");
  assert.equal(shim.classifyWsSend(null).kind, "ignore");
});
