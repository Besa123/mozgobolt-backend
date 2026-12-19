# Incident Debugging Method — Understand, Reproduce, Look, Bisect, One-Variable

Production debugging discipline for Kotlin/JVM, Ktor, Exposed, PostgreSQL, Valkey/Redis backends. Causal diagnosis and repair verification only — not prevention, detection, or triage. Every rule below is a hard step, not a suggestion; skipping one is how a one-hour hunt becomes a week.

## Understand the system before you change anything

- **Write the system map before diagnosing:** enumerate every module, API, and communication interface; state what each side sends, receives, and does with it. The part you did not study is where the bug usually hides.
- **Establish expected behavior first:** know the happy path, the contracts, and the failure modes. You cannot judge "why it is broken" without "how it is supposed to work".
- **Read the authoritative docs cover-to-cover, not just the sections that look important.** Skimming misses the one line that holds the clue. For internal systems read the functional spec, design specs, state machines, and source + comments.
- **Treat documentation as evidence of intent, not guaranteed truth.** Manuals, comments, and engineers can be wrong, and such errors create the hardest bugs. Verify details; do not trust memory for parameter order, defaults, limits, or expected behavior — look them up.
- **Do not lift a reference design or sample without validating its assumptions.** A copied design that works elsewhere does not prove it works in your use case; samples rarely model real-world error recovery.
- **Know your stack's normal behavior** (JVM memory visibility, DB isolation defaults, expected latency baselines, healthy log shape) so you can tell a fault from a normal observation.
- **Know your tools' blind spots:** a source debugger misses timing/concurrency problems; a profiler misses logic flaws; logs miss what was not logged; a low-sample-rate profiler misses short spikes. Match the tool to the fault class.

## Reproduce before you fix (make it fail)

- **Reproduce for three reasons:** to look at it, to focus on probable causes, and to tell whether a fix worked. A reproducible failure is both an observation window and a regression test.
- **One failure is not enough.** Write down each step, then replay your own written procedure from the beginning to confirm it really causes the failure. Record the initial state — it may be part of the trigger.
- **Stimulate the failure; do not simulate it.** Automate the real steps, generate the real input/load, or amplify a real condition. Reject guessed-mechanism simulations and "seemingly identical" environments — a simulation that fails differently is a new bug.
- **Do not over-amplify.** Stress that breaks a different component manufactures a new failure. If the failure changes character, the amplification — not the original bug — is responsible.
- **Intermittent failure still has a cause.** Candidate controlling conditions: initial state, input data, timing, outside processes/network traffic, uninitialized data, multithread interleavings. Vary one candidate and watch the failure frequency change; that variable is implicated.
- **Capture evidence on every run.** Log as much relevant runtime state as possible; after a failure, diff bad runs against good runs and look for the factor always-present-in-failure / absent-in-success — that is the signature.
- **Do not overfit coincidences.** With low-rate failures the samples are too few for "which hand pressed it" or "time of day" correlations. Only a factor consistently present/absent in a sufficient set is causal.
- **Do not declare a fix from a run count.** Better: find the trigger sequence — whenever it occurs the old code fails 100%; after the fix, wait for the sequence and show the failure does not occur.
- **"That can't happen" means your assumed mechanism can't happen, not that the report is false.** Accept the observation, discard the assumption, have the reporter reproduce it in the doubter's presence, then look where the real failure is.

## Quit thinking and look (observe the actual failure)

- **A hypothesis is only a search direction, never evidence.** Engineers can imagine more ways to fail than exist. Confirm or refute each guess by observation; if not confirmed, back up or bisect.
- **A symptom is not the failure.** "The endpoint returned 500" could be a dozen things. See the actual low-level failure — the wrong value, wrong argument, queue overrun, double write — or you may "fix" something that never broke.
- **Drill down until the visible failure leaves only a small set of possible causes**, then (and only then) inspect the code. Stop the moment the remaining candidates are few.
- **Judge a debugger by how few bad guesses they act on**, not how fast or clever the guesses are.
- **The narrow exception:** try a fix before observing only when the guess is both very likely and very easy to fix, with a cheap validation. A hard-to-reverse fix chosen by a weak guess is not.
- **Instrument from the start.** Build in debug hooks and observation (logs, metrics, trace IDs) as you write the code; thinking about what to instrument improves the design and prevents bugs.
- **When instrumenting later, start from the exact failing build and re-reproduce after adding the probe** — prove the probe did not hide the symptom.
- **Any instrument perturbs the system.** Extra logging changes timing and memory; use the least intrusive adequate method and always re-check the failure still reproduces.
- **Do not let logging become the bug.** Too much output slows the system or hides the failure; make verbosity selectable and judge its overhead.

## Divide and conquer (binary-search the broken half)

- **Halve the hiding place.** Repeatedly split the candidate space into a good half and a bad half, probe the boundary, and continue only into the half that still contains the transition. Every probe halves the remaining interval.
- **Two preconditions:** a known range that actually contains the bug, and a truthful directional oracle (you can tell which side you are on at each probe). A target outside the assumed range, an oracle that won't say "higher/lower", or one that changes its answer defeats convergence.
- **Get the range first; widen it when the boundary proves it wrong.** Assuming the whole system is the range is safe. Do not prematurely narrow to a suspected culprit, or the search closes on the edge and misses the bug.
- **Orient probes by flow: upstream = good, downstream = bad.** Good output at a probe → cause is downstream; bad output → upstream. For a crash, downstream is later in code flow. For a wrong calculation, inspect intermediate results midway.
- **Inject easy-to-spot patterns.** Feed a known, recognizable value (e.g. a fixed byte pattern or a known motion/input) so a wrong result is obvious and localizable; then confirm the pattern still reproduces the bug.
- **Start at the bad end, not the good end.** There are too many correct parts to verify; begin where the symptom is visible and work upstream. Use branch points as test points and follow only the implicated branch.
- **Fix the bugs you already know about first.** Multiple bugs hide each other; a known-wrong thing you are sure "can't affect this" often does.
- **Fix the noise first.** Uninitialized state, broken synchronization, or accidentally reentrant code inject randomness that hides everything else; clear it before attributing downstream intermittency to anything else. Do not over-clean style that is not causing the problem.

## Change one variable at a time

- **Rifle, not shotgun.** Changing several things at once and finding "it now works" leaves no idea which change fixed it — and may have broken previously good things.
- **Isolate one variable; hold everything else constant.** If the outcome surprises you while only one variable changed, the surprise is real evidence, not something to dismiss.
- **Revert any change that did not do what you expected — immediately.** It may have had an unexpected partial/harmful/masking effect; leaving failed experiments in place contaminates every later observation.
- **Grab the brass bar.** When alarms fire, observe everything and understand the state before operating anything; quick "fixes" while alarmed bury the original fault.
- **Become a differencing engine.** Put a good run and a bad run side by side and diff traces/logs; the difference is the clue. Leave only the bug as the difference (same machine, consecutive tries, same input/environment).
- **Instrument unrelated things too** — you do not yet know what is related; truly unrelated channels come out identical and can be skimmed.
- **Human judgment finds the difference, not naive automation.** Tools format and filter; they cannot decide which difference matters. If the suspect area is clean, read the whole log.
- **Bisect versions:** test successively older builds until the failure disappears, then forward until it reappears; the bug is bracketed to what changed between the two. Diff those two revisions with source control.
- **Classify the change before blaming it.** The new code may be faulty, incompatible, or merely the trigger that exposed a latent bug. Fix the latent hole, not just the trigger.

### Gates (must pass)

- [ ] System map + expected behavior written down before any diagnosis.
- [ ] Authoritative docs read cover-to-cover; parameter order/defaults/limits looked up, not remembered.
- [ ] Failure reproduced on demand; exact trigger sequence written and replayed from a known initial state.
- [ ] Actual low-level failure observed (not just the symptom label) before a causal fix.
- [ ] Divide-and-conquer probe states in advance what "good"/"bad" mean and which direction each outcome sends the search.
- [ ] Injected pattern confirmed to still reproduce the original failure before trusting downstream observations.
- [ ] Exactly one variable changed per experiment; anything not doing the expected thing reverted immediately.
- [ ] Regression bracketed to two adjacent revisions before blaming a change.
