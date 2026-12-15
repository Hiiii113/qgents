import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";

test("config_updated_from_truncated_log", () => {
  const cfg = JSON.parse(fs.readFileSync("config.json", "utf8"));
  assert.equal(cfg.shard, "eu-central-7");
  assert.equal(cfg.errorCode, "ERR_QUORUM_SPLIT_4821");
  assert.equal(cfg.retryMs, 2750);
});
