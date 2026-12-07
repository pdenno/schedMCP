# MiniZinc Modeling and Debugging

This guide has two parts. **Part I — Modeling Patterns** collects reusable formulations for the scheduling problems that come up in schedTBD solutions (parallel-machine assignment, sequencing, sequence-dependent setup, and two-stage flows with a shared downstream bottleneck). **Part II — Debugging and Solution Checking** covers techniques for debugging MiniZinc models and verifying solution correctness.

Reach for Part I when you are *writing* a model and want a formulation that is both correct and fast; reach for Part II when a model returns no answer, an unexpected UNSAT, or a wrong answer.

# Part I — Modeling Patterns

## Parallel machines with sequence-dependent setup: the immediate-predecessor chain

**When to use.** You must (a) assign each job to one of several eligible machines, (b) order the jobs on each machine, and (c) minimize a *sequence-dependent* changeover cost that depends on which job runs immediately after which (e.g. a material change costs 5h, a color change 3.5h) — with no two jobs overlapping on a machine. This is the injection-molding press-scheduling shape (presses = machines, molds/jobs, material/color changeovers), and applies to any parallel-machine problem with setup times.

**Why not the obvious formulations.**
- A to-the-minute disjunctive timeline (`no-overlap` over a fine time grid) tends to time out.
- "For every pair on the same machine, one starts after the other ends + setup" over-constrains: it spaces *every* pair by a setup rather than only *adjacent* ones, and it mis-counts the changeover objective.
- A `circuit`/TSP-per-machine formulation is correct but fiddly to set up with per-machine depots.

**The idea.** Represent each machine's schedule as a linked list (a *chain*) of jobs, where each job points to the one that immediately follows it. A changeover is then incurred on each *link* — and nowhere else — so the objective is exact.

### Variables
```minizinc
array[JOB] of var MACH:  mach;      % which machine job j runs on (eligible only)
array[JOB] of var 0..H:  start;     % start time of job j
array[JOB, JOB] of var bool: y;     % y[i,j] = "j runs immediately after i, same machine"
array[JOB] of var bool:  first;     % first[j] = "j is the first job on its machine"
```

### The load-bearing constraints
```minizinc
% Eligibility (example: machine must be capable of the job).
constraint forall(j in JOB)( capable(mach[j], j) );

% No self-links.
constraint forall(j in JOB)( not y[j,j] );

% (1) Exactly one "incoming": each job is either a machine's first job,
%     or has exactly one immediate predecessor.
constraint forall(j in JOB)(
  bool2int(first[j]) + sum(i in JOB where i != j)(bool2int(y[i,j])) = 1 );

% (2) At most one "outgoing": a job has at most one immediate successor.
constraint forall(i in JOB)( sum(j in JOB where j != i)(bool2int(y[i,j])) <= 1 );

% (3) A link stays on one machine.
constraint forall(i,j in JOB where i != j)( y[i,j] -> mach[i] = mach[j] );

% (4) At most ONE chain-start per machine.  <-- the constraint people forget
constraint forall(m in MACH)(
  sum(j in JOB)(bool2int(first[j] /\ mach[j] = m)) <= 1 );

% (5) Timing along each link: successor starts after predecessor ends + the
%     pair's setup.  Because dur+setup > 0 this ALSO forbids subtours (cycles).
constraint forall(i,j in JOB where i != j)(
  y[i,j] -> start[j] >= start[i] + dur[i] + setup(i,j) );
```

### Objective (exact changeover)
```minizinc
var int: totalChangeover = sum(i,j in JOB where i != j)( bool2int(y[i,j]) * setup(i,j) );
```

### Why it is correct — the subtle parts
- **Constraint (4) is the one people miss.** Constraints (1)–(3) alone permit *two separate chains* on one machine, and two parallel chains can overlap in time. Capping `first` at one per machine forces every job on a machine to trace its predecessors back to a single start — i.e. a single total order — which is what gives genuine no-overlap.
- **The timing constraint blocks subtours for free.** Since `dur[i] + setup(i,j) > 0`, time strictly increases along every link, so no cycle A→B→A can form. No separate anti-subtour machinery is needed.
- **The objective is exact:** `y[i,j]` is true only for immediate neighbors, so `sum(y*setup)` counts a changeover only on real adjacencies.

### Why it is fast
The sequencing is carried entirely by the boolean link variables `y` — there is no continuous no-overlap disjunction over a fine time grid — which CP-SAT handles well. On the CJ Industries press-scheduling run, 10 jobs / 4 presses with sequence-dependent setup solved in ~4s (an 8-job case in ~0.2s).

### Minimal runnable example
```minizinc
int: nJobs = 5;
int: nMach = 3;
set of int: JOB  = 1..nJobs;
set of int: MACH = 1..nMach;

array[JOB] of int: dur      = [10, 6, 8, 5, 7];
array[JOB] of int: material = [1, 1, 2, 2, 1];   % material of each job
array[JOB] of int: colour   = [1, 2, 1, 1, 1];   % colour of each job
int: H = 100;

% sequence-dependent setup: material change = 5, colour change = 2, none = 1
function int: setup(JOB: i, JOB: j) =
  if     material[i] != material[j] then 5
  elseif colour[i]   != colour[j]   then 2
  else 1 endif;

array[JOB] of var MACH:  mach;
array[JOB] of var 0..H:  start;
array[JOB,JOB] of var bool: y;
array[JOB] of var bool:  first;

constraint forall(j in JOB)( not y[j,j] );
constraint forall(j in JOB)( bool2int(first[j]) + sum(i in JOB where i!=j)(bool2int(y[i,j])) = 1 );
constraint forall(i in JOB)( sum(j in JOB where j!=i)(bool2int(y[i,j])) <= 1 );
constraint forall(i,j in JOB where i!=j)( y[i,j] -> mach[i] = mach[j] );
constraint forall(m in MACH)( sum(j in JOB)(bool2int(first[j] /\ mach[j]=m)) <= 1 );
constraint forall(i,j in JOB where i!=j)( y[i,j] -> start[j] >= start[i] + dur[i] + setup(i,j) );

var int: makespan = max(j in JOB)(start[j] + dur[j]);
var int: totalChangeover = sum(i,j in JOB where i!=j)( bool2int(y[i,j]) * setup(i,j) );

solve minimize 10*makespan + totalChangeover;

output [ "job \(j): machine \(mach[j]) start \(start[j]) end \(start[j]+dur[j])\n" | j in JOB ]
    ++ [ "makespan=\(makespan) totalChangeover=\(totalChangeover)\n" ];
```

Expected output (cp-sat):
```
job 1: machine 1 start 0 end 10
job 2: machine 2 start 0 end 6
job 3: machine 3 start 0 end 8
job 4: machine 3 start 9 end 14
job 5: machine 2 start 8 end 15
makespan=15 totalChangeover=3
```
Machine 2 runs job 2 then job 5 (a colour change, setup 2); machine 3 runs job 3 then job 4 (same material and colour, setup 1); machine 1 runs job 1 alone.

### Common extensions
- **Weighted tardiness / protected jobs.** Add `tardy[j] = max(0, start[j]+dur[j]-due[j])` and put it in the objective with a large weight for protected jobs so they are never sacrificed for cleaner sequencing, e.g. `minimize 1000*weightedTardy + 10*totalChangeover + oversize`.
- **Right-sized assignment tiebreak.** Add `oversize = sum(j in JOB)(machRank[mach[j]] - needRank[j])` with a tiny weight so a job does not land on an over-capable machine when a fitting one is free.

## Two serial bottlenecks with just-in-time release staggering

**When to use.** Work flows through two serial resource stages: a **stage-1 pool of parallel machines** (each runs one job at a time) that feeds — across a fixed per-job lag — a **single shared stage-2 machine** (also one job at a time), and you schedule against a due date on stage-2 completion. This is the bean-to-bar chocolate shape (stage 1 = several interchangeable melangers running a multi-day conche; a fixed aging lag; stage 2 = the one tempering/molding line), and applies to any *parallel-then-shared-bottleneck* flow with a mandatory inter-stage delay (cure/cool/rest/transport). You want to (a) protect high-priority commitments and (b) **not release every job into stage 1 early and then pile them up waiting for the shared stage-2 machine**.

**Why not the obvious formulations.**
- Scheduling only the stage-1 pool (the "obvious" bottleneck) and treating stage 2 as free lets a wave of jobs finish stage 1 together and jam the single shared machine — the schedule looks balanced upstream but misses due dates downstream.
- Minimizing *only* weighted tardiness gets the deadlines right but is indifferent to *when* stage 1 runs: with the shared stage-2 machine serializing anyway, a job can finish stage 1 days early and idle before its stage-2 slot. That "run early into a downstream jam" behavior reads as wrong to a production planner even when the due-date outcome is identical.

**The idea.** Model both stages explicitly (parallel no-overlap on stage 1, an inter-stage lag gate, single-machine no-overlap on stage 2), then make the objective **lexicographic**: a large-weight primary term protects commitments, and a small secondary term minimizes total inter-stage idle (`s2 − e1`). Minimizing that idle pulls each stage-1 start **as late as it can go without hurting a deadline** — i.e. it staggers releases just-in-time, so jobs finish stage 1 right before their shared-stage slot instead of early-and-waiting.

### Variables
```minizinc
array[JOB] of var 0..H: s1;      % stage-1 start
array[JOB] of var MACH: mach;    % which stage-1 (parallel) machine
array[JOB] of var 0..H: e1;      % stage-1 end
array[JOB] of var 0..H: s2;      % stage-2 (shared machine) start
array[JOB] of var 0..H: e2;      % stage-2 end = real completion
```

### The load-bearing constraints
```minizinc
constraint forall(j in JOB)( e1[j] = s1[j] + p1[j] );

% Stage 1: no two jobs overlap on the same parallel machine.
constraint forall(i,j in JOB where i < j)(
  mach[i] != mach[j] \/ e1[i] <= s1[j] \/ e1[j] <= s1[i] );

% Inter-stage lag gate (aging / curing / cooling), THEN stage 2.
constraint forall(j in JOB)( s2[j] >= e1[j] + lag[j] );
constraint forall(j in JOB)( e2[j] = s2[j] + p2[j] );

% Stage 2: the single shared machine runs one job at a time.
constraint forall(i,j in JOB where i < j)(
  e2[i] <= s2[j] \/ e2[j] <= s2[i] );

array[JOB] of var 0..H: tardy;
constraint forall(j in JOB)( tardy[j] = max(0, e2[j] - due[j]) );
```

### Objective (lexicographic: protect first, then stagger)
```minizinc
var int: weightedTardy = sum(j in JOB)( w[j] * tardy[j] );
var int: wipWait       = sum(j in JOB)( s2[j] - e1[j] );   % idle between stages
solve minimize 1000*weightedTardy + wipWait;
```
The `1000` must exceed the largest achievable `wipWait` so the secondary term can never buy a worse deadline outcome — it only breaks ties *among* minimum-weighted-tardiness schedules.

### Why it is correct — the subtle parts
- **The two no-overlap families are on different resources.** Stage 1 is guarded *per machine* (the `mach[i] != mach[j]` disjunct), so parallel jobs coexist; stage 2 is guarded unconditionally, so it truly serializes. Mixing these up (e.g. a global no-overlap over both) silently over-constrains.
- **The lag gate is what makes `due` a real completion date.** Because `s2 ≥ e1 + lag`, the model cannot "hide" the mandatory rest/cure time; tardiness is measured on `e2`, the genuine ship-ready day.
- **The secondary term never sacrifices a deadline.** With the `1000` scale, any schedule that reduces `weightedTardy` dominates every schedule that only reduces `wipWait`, so staggering is strictly a tie-break.

### Why it is fast
Both stages are carried by start-time variables with pairwise no-overlap disjunctions (no fine-grained time-indexed `cumulative`), which CP-SAT handles well; the lexicographic objective adds one linear term. On the Askinosie run, 6 jobs / 3 stage-1 machines / 1 shared stage-2 machine solved in ~0.15s.

### Minimal runnable example
```minizinc
int: nMach = 2;
int: nJobs = 4;
set of int: MACH = 1..nMach;
set of int: JOB  = 1..nJobs;

array[JOB] of int: p1  = [ 3,  3,  2,  2];   % stage-1 processing
array[JOB] of int: lag = [ 1,  1,  1,  1];   % forced inter-stage delay
array[JOB] of int: p2  = [ 1,  1,  1,  1];   % stage-2 processing
array[JOB] of int: due = [ 5,  5,  6,  9];   % due on stage-2 completion
array[JOB] of int: w   = [10,  8,  5,  2];   % priority weight
int: H = 40;

array[JOB] of var 0..H: s1;   array[JOB] of var MACH: mach;  array[JOB] of var 0..H: e1;
array[JOB] of var 0..H: s2;   array[JOB] of var 0..H: e2;

constraint forall(j in JOB)( e1[j] = s1[j] + p1[j] );
constraint forall(i,j in JOB where i<j)( mach[i]!=mach[j] \/ e1[i]<=s1[j] \/ e1[j]<=s1[i] );
constraint forall(j in JOB)( s2[j] >= e1[j] + lag[j] );
constraint forall(j in JOB)( e2[j] = s2[j] + p2[j] );
constraint forall(i,j in JOB where i<j)( e2[i]<=s2[j] \/ e2[j]<=s2[i] );

array[JOB] of var 0..H: tardy;
constraint forall(j in JOB)( tardy[j] = max(0, e2[j] - due[j]) );

var int: weightedTardy = sum(j in JOB)( w[j]*tardy[j] );
var int: wipWait       = sum(j in JOB)( s2[j]-e1[j] );
solve minimize 1000*weightedTardy + wipWait;

output [ "job \(j): mach \(mach[j]) s1=\(s1[j]) e1=\(e1[j]) s2=\(s2[j]) e2=\(e2[j])"
      ++ " (due \(due[j])) \(if fix(tardy[j])>0 then "LATE \(fix(tardy[j]))" else "ok" endif)\n" | j in JOB ]
    ++ [ "weightedTardy=\(weightedTardy) wipWait=\(wipWait)\n" ];
```

Expected output (cp-sat):
```
job 1: mach 1 s1=0 e1=3 s2=4 e2=5 (due 5) ok
job 2: mach 2 s1=1 e1=4 s2=5 e2=6 (due 5) LATE 1
job 3: mach 1 s1=3 e1=5 s2=6 e2=7 (due 6) LATE 1
job 4: mach 2 s1=4 e1=6 s2=7 e2=8 (due 9) ok
weightedTardy=13 wipWait=4
```
The shared stage-2 machine is genuinely over capacity here (four jobs need it around days 4–7), so `weightedTardy=13` is unavoidable and the two lowest-priority-of-the-tight jobs slip. What the secondary term changes is the *release timing*: **drop `+ wipWait`** and the solver returns the same `weightedTardy=13` and the same tardiness, but `wipWait=6` with starts `s1=[0,0,3,3]` — job 2 finishes stage 1 on day 3 and then idles two days waiting for the shared machine. With `+ wipWait`, `s1=[0,1,3,4]`: job 2 is released a day later and the low-priority job 4 is held three days, so nothing finishes stage 1 early and piles up. Same deadlines, staggered releases.

### Common extensions
- **Hold lower-priority work upstream.** Because low-weight jobs contribute little to `weightedTardy`, the primary term already declines to give them scarce early stage-1 slots — they are pushed later automatically. To *report* which job was held, look for a low-weight job with `s1[j] > 0` while higher-weight jobs start at 0.
- **Diagnose the pinch point (in post-processing, not the model).** A miss is "stage-2 bound" if the job could have completed on time with the shared machine free the instant its lag ends (`e1 + lag + p2 <= due`) and "stage-1 bound" otherwise. **Caveat:** the `wipWait` term deliberately delays unavoidably-late jobs (starting them early buys nothing), which inflates their `e1` and can make them *look* stage-1-bound. Compute the pinch against an earliest-feasible `e1` lower bound, or keep the diagnosis advisory — do not drive model constraints from it.
- **Report the shared-stage window.** When `sum(p2)` over the active jobs fills `max(e2) − min(s2)` with no idle, the shared stage is the binding constraint; surface that plus the least-damaging options (add a stage-2 shift, or move a slack due date) rather than only flagging lateness.

# Part II — Debugging and Solution Checking

This guide covers techniques for debugging MiniZinc models and verifying solution correctness, based on methodologies developed for teaching discrete optimization.

## Overview

Debugging optimization models presents three common challenges:

1. **No answer returned** - The solver runs indefinitely
2. **Unexpected unsatisfiability** - The solver reports no solution exists when one should
3. **Incorrect answers** - The solver returns solutions that don't satisfy the actual problem requirements

This guide focuses primarily on the third issue—verifying and debugging incorrect solutions—using MiniZinc's solution checking capabilities.

## 1. Solution Checking Fundamentals

### Basic Approach: Checking Against a Correct Model

The simplest way to verify a candidate solution is to encode decision variable values in a data file (.dzn) format and run them against a known-correct model.

**Example: Graph Coloring Problem**

Correct model (`color.mzn`):
```minizinc
int: n;
set of int: NODE = 1..n;
int: m;
set of int: EDGE = 1..m;
array[EDGE] of NODE: from;
array[EDGE] of NODE: to;
int: k;
set of int: COLOR = 1..k;

array[NODE] of var COLOR: x;  % color of each node
var NODE: nc;                  % number of colors used

constraint forall(e in EDGE)(x[from[e]] != x[to[e]]);
constraint nc = max(x);

solve minimize nc;
```

Data file (`small.dzn`):
```minizinc
n = 5;
m = 6;
k = 4;
from = [1,1,2,3,3,4];
to = [2,4,3,4,5,5];
```

To check a candidate solution:
```bash
minizinc color.mzn small.dzn -D"x = [1,2,3,3,2]; nc = 3;"
```

If the solution is incorrect, MiniZinc returns `=====UNSATISFIABLE=====`.

### Important Caveat: Symmetry Breaking

Models used for solving often include symmetry or dominance breaking constraints that improve solver performance but are not required of valid solutions. **Do not use such models for checking**, as they may reject valid solutions.

**Example of problematic symmetry breaking:**
```minizinc
include "value_precede_chain.mzn";
constraint value_precede_chain([i | i in COLOR], x);
```

This would incorrectly reject the valid solution `x = [2,1,2,1,3]; nc = 3;`.

## 2. Creating Informative Solution Checkers

Default MiniZinc error messages are often cryptic. Build dedicated checking models that provide meaningful feedback.

### Step 1: Relax Type Declarations

Allow the checker to read potentially malformed input without crashing:

```minizinc
% Instead of: array[NODE] of var COLOR: x;
array[int] of int: x;
int: nc;
```

### Step 2: Explicit Type/Domain Checks

Use assertions with custom error messages:

```minizinc
constraint assert(index_set(x) = NODE,
	"x array must be indexed from 1..\(n)\n");

constraint forall(i in index_set(x))
	(assert(x[i] in COLOR,
		"x[\(i)] is not a correct COLOR (1..\(k))\n"));

constraint assert(nc in COLOR,
	"nc does not take a value in 1..\(k)\n");
```

### Step 3: Build a Check Library

Create reusable checking functions:

```minizinc
% Returns true if check passes, outputs error message if not
test check(bool: b, string: s) =
	if b then true else trace("ERROR: " ++ s, false) endif;

test check_int(int: x, set of int: vals, string: name) =
	check(x in vals, "integer " ++ name ++ " is not in values \(vals)\n");

test check_array(array[int] of int: x, int: length,
				 set of int: vals, string: name) =
	check(length(x) = length, name ++ " is not of length \(length)\n") /\
	forall(i in index_set(x))
		(check(x[i] in vals, name ++ "[\(i)] = \(x[i]) " ++
			   "is not in values \(vals)\n"));

test check_alldifferent(array[int] of int: x, string: name) =
	forall(i, j in index_set(x) where i < j)
		(check(x[i] != x[j], name ++ "[\(i)] = \(x[i]) = " ++
			   name ++ "[\(j)] when they should be different\n"));
```

### Step 4: Check Constraints with Detailed Messages

```minizinc
constraint forall(e in EDGE)
	(check(x[from[e]] != x[to[e]],
		"The nodes \(from[e]) and \(to[e]) (endpoints of edge \(e))" ++
		" have the same color \(x[from[e]])\n"));

constraint forall(i in NODE)
	(check(nc >= x[i],
		"nc = \(nc) is less than color \(x[i]) of node \(i)\n"));

constraint check(nc <= max(x),
	"nc = \(nc) is greater than max(\(x))\n");
```

## 3. Handling Hidden Variables

Many models use auxiliary variables that are functionally defined by decision variables but make constraints easier to express. These create special challenges for solution checking.

### Example: Photo Lineup Problem

```minizinc
int: n;
set of int: PERSON = 1..n;
enum GENDER = { M, F, O };
array[PERSON] of GENDER: g;
set of int: POSN = 1..n;

array[PERSON] of var POSN: pos;     % decisions: position for each person

array[POSN] of var PERSON: who;     % view: person at each position
include "inverse.mzn";
constraint inverse(pos, who);        % channel between views

constraint forall(i in 1..n-2)
	(g[who[i]] != g[who[i+1]] \/ g[who[i+1]] != g[who[i+2]]);

solve minimize sum(i in 1..n-1)(abs(pos[i] - pos[i+1]));
```

### Building a Checker with Hidden Variables

The key insight: guard hidden variable constraints and move all checking to the output statement.

```minizinc
int: n;
set of int: PERSON = 1..n;
enum GENDER = { M, F, O };
array[PERSON] of GENDER: g;
set of int: POSN = 1..n;

array[int] of int: pos;
int: _objective;
array[POSN] of var int: who;

include "inverse.mzn";
include "alldifferent.mzn";

% Only assert inverse if pos is valid; otherwise give default values
constraint if forall(i in index_set(pos))(pos[i] in POSN) /\
			  alldifferent(pos)
		   then inverse(pos, who)
		   else forall(i in 1..n)(who[i] = 1) endif;

solve satisfy;

output [if check_array(pos, n, POSN, "pos") /\
		   check_alldifferent(pos, "pos") /\
		   check_array(fix(who), n, PERSON, "who") /\
		   forall(i in 1..n-2)
			   (check(g[fix(who[i])] != g[fix(who[i+1])] \/
					  g[fix(who[i+1])] != g[fix(who[i+2])],
				   "three people of the same gender \(g[fix(who[i])])" ++
				   " in positions \(i)..\(i+2)\n")) /\
		   let { int: obj = sum(i in 1..n-1)(abs(pos[i] - pos[i+1])); } in
			   check(obj = _objective,
				   "calculated objective \(obj) " ++
				   "does not agree with computed value \(_objective)\n")
		then "CORRECT: All constraints hold"
		else "INCORRECT" endif];
```

**Key techniques:**
- Use `fix()` to coerce variable types to fixed values in output
- Use lazy conjunction (`/\`) so checks short-circuit on failure
- Guard hidden variable constraints with validity checks
- Recalculate objectives independently and verify

## 4. Standardizing Solution Output

### Using `check_output` Annotation

Mark decision variables for automatic output formatting:

```minizinc
array[NODE] of var COLOR: x :: check_output;
var NODE: nc :: check_output;
```

Then run with:
```bash
minizinc --output-mode dzn mycolor.mzn small.dzn
```

### Capturing Objective Values

Use `--output-objective` to include the objective in output:
```bash
minizinc --output-mode dzn --output-objective mycolor.mzn small.dzn
```

The objective is available as the special variable `_objective`.

## 5. Complete Checker Template

Follow this pattern for building effective solution checkers:

```minizinc
% 1. Data declarations (same as original model)
int: n;
% ... other data ...

% 2. Decision variables with RELAXED types
array[int] of int: x;  % Not array[NODE] of var COLOR
int: _objective;

% 3. Hidden variables (if needed)
array[POSN] of var int: who;

% 4. Guard hidden variable constraints
constraint if <validity_check> then <hidden_constraint>
		   else <default_values> endif;

solve satisfy;

% 5. Include check library
include "check.mzn";

% 6. All checks in output statement
output [
	if check_array(x, n, VALID_DOMAIN, "x") /\
	   % ... type checks ...
	   % ... constraint checks using check() ...
	   let { int: computed_obj = <objective_calculation>; } in
		   check(computed_obj = _objective,
			   "objective mismatch: computed \(computed_obj), " ++
			   "given \(_objective)\n")
	then "CORRECT: All constraints hold"
	else "INCORRECT" endif
];
```

## 6. Debugging Workflow

### For Learners/Developers

1. **Run with small instances first** - Easier to inspect and understand failures
2. **Check ALL solutions** - Bugs may only manifest in some solutions
   ```bash
   minizinc --all-solutions model.mzn data.dzn
   ```
3. **Use the checker iteratively** - Fix one error at a time
4. **Verify objective calculations** - A common source of errors

### For Model Authors

1. **Build checkers alongside models** - Easier when constraints are fresh in mind
2. **Decompose complex constraints** - Better error localization
3. **Include boundary cases** - Test edge conditions
4. **Keep checking models separate from solving models** - Avoid symmetry breaking contamination

## 7. Integration with MiniZinc IDE

### Project Structure

```
project/
├── model.mzn        # Learner's model
├── model.mzc        # Checking model (reserved extension)
├── data1.dzn
├── data2.dzn
└── README.md
```

The `.mzc` extension triggers a "CHECK" button in the IDE that:
1. Runs the model with `--output-mode dzn --output-objective`
2. Passes each solution to the checking model
3. Displays feedback

### Distribution Options

- **Plain text** - For self-directed learning
- **Obfuscated** - Simple barrier (rot13 or binary AST)
- **Encrypted** - For assessed work (not fully secure)
- **Online only** - Most secure; checker never leaves server

## 8. Automatic Grading

Extend checkers to include grading:

```minizinc
array[int] of int: objvalue;  % objective thresholds
array[int] of int: marks;     % corresponding marks

% ... checking code ...

then let { int: i = min(j in index_set(objvalue)
						where objvalue[j] >= _objective)(j);
		   int: mark = marks[i]; } in
	 "CORRECT: All constraints hold: MARK=\(mark)\n"
else "INCORRECT: MARK=0\n" endif ];
```

Example grading data:
```minizinc
objvalue = [11, 16, 56];  % objective thresholds
marks = [5, 3, 2];        % 5 for optimal (≤11), 3 for good (≤16), 2 for feasible
```

## References

- Coffrin, C., Liu, S., Stuckey, P.J., & Tack, G. "Solution Checking with MiniZinc." CP 2017.
- MiniZinc documentation: https://www.minizinc.org/doc-latest/
