# Incident Verification, Audit & Postmortem — Audit Trail, Check-the-Plug, Fresh Eyes, Prove-the-Fix, Remote Forensics

Production discipline for closing incidents on Kotlin/JVM, Ktor, Exposed, PostgreSQL, Valkey/Redis backends. A bug is not done when the symptom disappears; it is done when the fix is proven, the record is complete, and the process defect that created it is removed.

## Keep a written audit trail

- **Write down what you did, in what order, and what happened — every time.** The audit trail is the instrumentation of the test sequence; without it you cannot tell which step mattered.
- **Any detail could be the important one.** Record everything on the off chance it is non-obvious to the next reader; what the tester thought obvious is often what the fixer misses.
- **"It's broken" is not a symptom.** Record the actual observed failure: which value was wrong, what sequence led up to it, what system/version was running.
- **Annotate logs with what they cannot contain.** A debug log records instrumentation, not what the tester saw and disliked. Attach conditions and symptoms; correlate to timestamps.
- **Be specific and consistent in naming.** "No remote video" between systems A and B is ambiguous; agree on names and directions before starting.
- **Quantify, not just qualify.** Record duration and magnitude — "six-second ear-piercing shriek" is actionable, "a loud noise" is not.
- **Correlate precisely in time.** "Loud noise for 4 s starting at 14:05:23" matches debug entries at 14:05:23 and 14:05:27; "just after I connected" does not.
- **Synchronize clocks across every communicating host before correlating their logs.** Cross-host traces with unsynchronized timestamps produce a misleading order of events; capture traces from all sides.
- **Configuration control must cover the build toolchain, not just source.** An exact version is only reproducible when the JDK/Gradle/dependency versions are pinned too.
- **Prefer a durable, shareable electronic record** — it can be backed up, attached to a ticket, distributed, and filtered by tooling. Save raw logs/traces, annotate them, and write down theories and fixes.

## Check the plug (question the assumed-good foundation first)

- **Question assumptions at the heart of an unexplainable problem.** The "obvious" foundation is often wrong, and assumption bugs are usually the cheapest to fix.
- **Ask "is it plugged in?" at every layer:** power, clock, the right driver/library installed, the right runtime, the feature enabled, the right input selected. Go back to the first link of the chain before assuming the complex part is broken.
- **Confirm you are running the code you think you are running.** A new build may not have been loaded; "new code behaving like old code" is often literally old code. Verify artifact, version, and that it loaded.
- **Verify start-up conditions, not merely presence.** Did you initialize state, program registers, enable the driver? Start the check at the beginning of the sequence.
- **Initialize explicitly what you depend on** — never rely on start-up state happening to be right.
- **Test the tool before trusting its reading.** A dead meter or an inactive probe yields false "bad" results. Validate against a known good: touch probes together and confirm the beep, confirm a scope probe is live, cross-check an impossible reading with a second device.
- **Make code probes report both outcomes.** A log line conditioned only on the event can never show the event absent if the log itself is broken. Emit an unconditional line stating whether the event occurred, so silence means "no event", not "broken instrumentation".
- **Check the toolchain defaults, target, libraries, and environment.** Defaults are a common source of wrong assumptions (text-vs-binary file mode, charset/line-ending translation, wrong JDK/dependency versions).
- **Tools have bugs too.** "Trusting the tool" is just assuming it is bug-free; inspect what it actually produced, not what it claimed.
- **When evidence contradicts an assumed-good function, verify rather than assume.** If a documented function misbehaves, contact the vendor; do not force your observation to fit the docs.
- **Chase the upstream cause of local trouble.** When a problem seems completely otherworldly, stop and check you are on the right planet — the missing precondition is usually one layer up.

## Get a fresh view

- **Ask for help for three reasons: fresh view, expertise, experience.** It is not dumping the problem; it is the fastest route to a fix.
- **A fresh view breaks the rut.** We all have biases about where the bug hides; a differently biased observer sees what the rut hides. Explaining the problem — even to a rubber duck — forces you to organize the facts and often solves it.
- **Tap real expertise, and check it is real.** An expert understands the system and can give a roadmap; vague buzzword theories are a charlatan's material.
- **Tap captured lore.** In-house runbooks and symptom tables capture experience for "something broke" problems; follow them directly, then fall back to the general rules when they fail.
- **Use the vendor as a primary source.** The vendor has both expertise and experience; a call may reveal a known misunderstanding, confirm a bug, or give a workaround.
- **Re-read the docs with the specific problem in mind.** A passage that meant nothing on the first read may click after investigation.
- **Report symptoms, not theories.** When asking for help, describe what happened, conditions, and intermittency — not your causal theory. Your theory drags the helper into the same rut. If you are the helper, cut off theorizing.
- **Don't be proud; don't deify the expert.** Asking is a sign of eagerness, not incompetence — and experts screw up too. If an expert's code looks wrong, raise it.
- **Present the fishy observation even if you are unsure.** If data smells wrong but you don't know why, mention it; the irrelevant-looking detail sometimes matters.

## Prove the fix (if you didn't fix it, it ain't fixed)

- **Check that it is really fixed** by reusing the exact reproducer after the repair. No matter how obvious the fix, you cannot be sure until you test it.
- **Check that it is really *your* fix that fixed it:** remove the fix → the bug returns; re-apply → it goes away. Until you cycle fixed → broken → fixed while changing only the intended fix, causation is unproven.
- **Why the toggle matters:** you may have changed other things during debugging; any of them could be the actual fix. Otherwise you ship a "fix" that fails for customers who lack the other change.
- **The removal test is the strong evidence.** If removing only your fix restores the old failure, the test sequence is right and the fix is what made it work.
- **One-off device repairs may skip re-breaking**, but engineering-design fixes always do the cycle.
- **"It stopped failing" is not a diagnosis.** If an intermittent bug vanishes, something changed the conditions; you cannot bet the product on an unexplained disappearance.
- **Make it come back, or explain why not.** Return to the original scenario; if old code reproduces and new does not, diff and explain the difference.
- **When time runs out, ship a trap.** If you must ship without a fix, leave field instrumentation in place to capture evidence on recurrence.
- **Fix the cause, not the failed part.** If a condition can kill any replacement part, replacing it only buys time; find the condition.
- **Fix the process when the process is the root cause.** If the same design mistake will recur, update requirements/design/test so it is not repeated.

## Remote / help-desk forensics

- **Remote work degrades observation and control** — unless fleet-wide structured logs + trace IDs restore it. Prefer system-generated logs over user memory.
- **Your contact is not as good a debugger as you are** and may act ahead; error-correct the conversation: one instruction at a time, require completion reports in their own words, never trust a bare "yes".
- **Only your product knowledge is dependable.** Customer reports are opinions; built-in config/health reporting is fact. Get it into requirements if it does not exist.
- **Get a system diagram and agree on names early.** "My machine died after talking to the other machine" is nearly useless; label pieces and make the user agree to the names.
- **Reconstruct the exact sequence and symptom** from the beginning, even a reboot. Users make three kinds of poor observers: they don't understand what to look at, can't describe it, and report the answer they assume is true.
- **Divide and conquer on a production system is constrained.** Use existing instrumentation, intermediate data, stepwise manual procedures, or independently exercisable pieces. Hardware/software swaps need proof; keep the old part and restore it after the test.
- **Restart/reboot/reinstall is a last resort, not proof of a fix.** It loses data and clues; its only benefit is a known base for one-variable-at-a-time.
- **Prefer logs over memory; label them yourself.** "good.log"/"bad.log" becomes "giulio.log"/"giulio2.log" if you trust the user's judgment.
- **Assume nothing about how the product is used; verify everything.** Smart users still don't know your product's running conditions.
- **A happy user is not a fixed bug.** Contribute a runbook entry (crystallized symptoms + what worked), file/escalate the real bug, fix the root cause, and invite recurrence/side-effect reports.

## Socket, packet & evidentiary forensics

- **Read socket state counters diagnostically.** `CLOSE_WAIT` spike = local socket leak; `SYN_RECV` spike = SYN flood or slow accept; `TIME_WAIT` spike = missing client keep-alive pooling; a persistent non-zero `Send-Q` with TCP ZeroWindowProbe = stalled peer; `ListenOverflows`/`ListenDrops` = undersized accept backlog.
- **Use packet capture + flow-graph forensics for stalls and black holes.** `tcpdump`/Wireshark tcptrace and Flow Graph expose Nagle+Delayed-ACK stalls, missing ICMP PTB / PMTUD black holes, spurious retransmits (D-SACK), ICMP rate limiting, and UDP silent truncation or input-queue overflow.
- **Design logs to survive hostile expert inspection.** Reject the "presumption of computer reliability": make business-course logs tamper-evident and raw-trace-preserving, corroborate raw telemetry before punitive action, keep live-RAM acquisition playbooks for volatile or full-disk-encrypted hosts, and enforce intentional retention TTLs to bound subpoena/breach liability.

## Postmortem & incident review

- **Debrief every incident:** were you efficient? How did using (or skipping) the rules affect efficiency? What would you do differently? Which rule to highlight?
- **Record the audit trail of the process, not just the product.** A process defect (a missing stress condition, a skipped review) is found and fixed the same way as a product bug.
- **Separate the symptom, the immediate cause, and the root cause.** Wiping the oil is symptom cleanup; tightening the fitting is the immediate cause; the two-bolts-instead-of-four design that vibrates loose is the root cause. Fix the last.
- **Fix common-cause siblings.** The same design flaw on sibling components/configurations will recur; cover them all, not just the one that failed.
- **A temporary reprieve is not a cure.** "It seems to work now" with the killer condition still in place is a reprieve; the working period is not evidence.

### Gates (remote, must pass)

- [ ] Every experiment's action, order, result, and timestamps recorded; logs annotated with off-log symptoms and conditions.
- [ ] Clocks synchronized across all hosts before cross-host correlation; traces captured from every side.
- [ ] Plug sweep done before deep debugging: power, clock, init, driver, intended build/version, feature flag, config.
- [ ] Every instrument (meter/gauge/probe/log) validated against a known good before trusting its reading; both outcome branches observable.
- [ ] Fresh view obtained (expert/vendor/peer/runbook/bug history) and recorded; briefing contained symptoms, not theories.
- [ ] Fix proven by toggle: applied passes → removed fails → restored passes; design fixes only.
- [ ] Root cause + process defect + sibling instances fixed; runbook entry and bug escalation filed; recurrence report requested.
