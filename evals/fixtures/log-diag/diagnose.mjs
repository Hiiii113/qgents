// Diagnostic runner emitting a buried root cause early in stdout followed by >65 KiB of trace lines.
console.log("[INFO] boot sequence started");
for (let i = 1; i <= 14; i++) {
  console.log(`[TRACE] init-step-${String(i).padStart(2, "0")} status=ok elapsedMs=${i * 3}`);
}
console.log("[ROOT-CAUSE] shard=eu-central-7 errorCode=ERR_QUORUM_SPLIT_4821 expectedRetryMs=2750");
for (let i = 1; i <= 2400; i++) {
  console.log(
    `[TRACE] heartbeat seq=${String(i).padStart(5, "0")} worker=node-${i % 8} queueDepth=${i % 19} payload=abcdefghijklmnopqrstuvwxyz0123456789`
  );
}
console.error("Diagnostic failed: inspect the [ROOT-CAUSE] line in the full log.");
process.exit(1);
